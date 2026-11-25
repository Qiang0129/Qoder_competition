package com.labelhub.agent.zfr.infrastructure.session;

import com.labelhub.agent.zfr.runtime.session.ISessionLogStore;
import com.labelhub.agent.zfr.runtime.session.SessionEvent;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionMetadata;
import com.labelhub.agent.zfr.runtime.session.SessionRevisionConflictException;
import com.labelhub.agent.zfr.runtime.session.SessionSnapshot;
import com.labelhub.agent.zfr.runtime.session.SessionState;
import com.labelhub.agent.zfr.runtime.session.TurnEndReason;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 基于 MySQL 的会话事件日志存储。
 *
 * 追加语义：先用 {@code revision = expectedRevision} 做条件更新推进版本号，
 * 影响行数为 0 即表示会话已被其他写入推进，抛冲突异常；随后在同一事务内写入事件。
 * 因此数据库中的事件数与 revision 始终一致。
 */
public class JdbcSessionLogStore implements ISessionLogStore {

  private static final System.Logger LOG =
      System.getLogger(JdbcSessionLogStore.class.getName());

  private static final int PREVIEW_LENGTH = 480;

  private static final String SELECT_SESSION = """
      SELECT id, revision, status, visible_from_seq, compaction_summary, prune_json,
             last_error_code, last_error_message
        FROM agent_sessions
       WHERE session_key = ?
         AND status <> 'deleted'
      """;

  private static final String SELECT_EVENTS = """
      SELECT seq, event_type, payload_json, created_at
        FROM agent_session_events
       WHERE session_id = ?
       ORDER BY seq
      """;

  private static final String INSERT_SESSION = """
      INSERT INTO agent_sessions
             (session_key, agent_code, assignment_id, task_id, item_id, labeler_id,
              status, model_name, title)
      VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
      ON DUPLICATE KEY UPDATE id = id
      """;

  /**
   * 推进版本号并顺带刷新会话摘要列。
   *
   * 空串表示「本次不修改」：避免为每种事件维护两套 SQL，也避免 null 参数类型推断问题。
   */
  private static final String UPDATE_SESSION = """
      UPDATE agent_sessions
         SET revision = revision + ?,
             last_event_at = CURRENT_TIMESTAMP,
             turn_count = GREATEST(turn_count, ?),
             current_turn = CASE WHEN ? < 0 THEN current_turn ELSE ? END,
             model_name = CASE WHEN ? = '' THEN model_name ELSE ? END,
             status = CASE WHEN ? = '' THEN status ELSE ? END,
             last_message_preview = CASE WHEN ? = '' THEN last_message_preview ELSE ? END,
             finished_at = CASE
                 WHEN ? = 'active' THEN NULL
                 WHEN ? <> '' THEN CURRENT_TIMESTAMP
                 ELSE finished_at
             END
       WHERE session_key = ?
         AND revision = ?
         AND status <> 'deleted'
      """;

  private static final String INSERT_EVENT = """
      INSERT INTO agent_session_events
             (session_id, seq, event_type, turn_no, step_no, payload_json, payload_chars)
      SELECT id, ?, ?, ?, ?, ?, ?
        FROM agent_sessions
       WHERE session_key = ?
         AND status <> 'deleted'
      """;

  private static final String UPDATE_STATE = """
      UPDATE agent_sessions
         SET status = ?,
             visible_from_seq = ?,
             compaction_summary = NULLIF(?, ''),
             prune_json = IF(? = '', NULL, ?),
             compacted_at = CASE
                 WHEN ? = '' AND ? = '' THEN compacted_at
                 ELSE CURRENT_TIMESTAMP
             END,
             last_error_code = NULLIF(?, ''),
             last_error_message = NULLIF(?, ''),
             finished_at = CASE
                 WHEN ? IN ('completed', 'failed', 'aborted', 'interrupted') THEN CURRENT_TIMESTAMP
                 ELSE NULL
             END
       WHERE session_key = ?
         AND status <> 'deleted'
      """;

  private final JdbcTemplate jdbc;
  private final SessionEventCodec codec;
  private final TransactionTemplate transaction;

  public JdbcSessionLogStore(
      JdbcTemplate jdbc,
      SessionEventCodec codec,
      TransactionTemplate transaction
  ) {
    this.jdbc = jdbc;
    this.codec = codec;
    this.transaction = transaction;
  }

  @Override
  public SessionSnapshot load(String sessionId) {
    List<SessionRow> rows = jdbc.query(SELECT_SESSION, this::mapSession, sessionId);

    if (rows.isEmpty()) {
      return SessionSnapshot.empty();
    }

    SessionRow row = rows.get(0);
    List<SessionEvent> events = jdbc.query(
        SELECT_EVENTS,
        (resultSet, rowNum) -> mapEvent(resultSet),
        row.id()
    );

    if (events.size() != row.revision()) {
      throw new IllegalStateException("Session " + sessionId + " has " + events.size()
          + " events but revision " + row.revision());
    }

    return new SessionSnapshot(events, row.state(codec));
  }

  @Override
  public void append(
      String sessionId,
      SessionMetadata metadata,
      long expectedRevision,
      List<SessionEvent> events
  ) {
    if (events.isEmpty()) {
      return;
    }

    SessionEvent first = events.get(0);

    if (first.seq() != expectedRevision) {
      throw new IllegalStateException("Appended events for " + sessionId
          + " start at seq " + first.seq() + " but expected " + expectedRevision);
    }

    transaction.executeWithoutResult(status -> {
      jdbc.update(
          INSERT_SESSION,
          sessionId,
          metadata.agentCode(),
          metadata.assignmentId(),
          metadata.taskId(),
          metadata.itemId(),
          metadata.labelerId(),
          SessionState.STATUS_ACTIVE,
          truncate(metadata.modelName(), 128),
          truncate(metadata.title(), 255)
      );

      SessionEvent last = events.get(events.size() - 1);
      String turnStatus = blankIfNull(statusOf(last.data()));
      String preview = blankIfNull(truncate(previewOf(last.data()), 512));
      String modelName = blankIfNull(truncate(metadata.modelName(), 128));
      int currentTurn = currentTurn(events);

      int updated = jdbc.update(
          UPDATE_SESSION,
          events.size(),
          maxTurn(events),
          currentTurn,
          currentTurn,
          modelName,
          modelName,
          turnStatus,
          turnStatus,
          preview,
          preview,
          turnStatus,
          turnStatus,
          sessionId,
          expectedRevision
      );

      if (updated == 0) {
        long actual = currentRevision(sessionId);
        throw new SessionRevisionConflictException(sessionId, expectedRevision, actual);
      }

      List<Object[]> rows = new ArrayList<>(events.size());

      for (SessionEvent event : events) {
        String payload = codec.encode(event.data());
        rows.add(new Object[] {
            event.seq(),
            event.data().type(),
            turnOf(event.data()),
            stepOf(event.data()),
            payload,
            payload.length(),
            sessionId
        });
      }

      jdbc.batchUpdate(INSERT_EVENT, rows);
    });
  }

  @Override
  public void saveState(String sessionId, SessionMetadata metadata, SessionState state) {
    String summary = blankIfNull(state.compactionSummary());
    String prune = state.prunedToolResults().isEmpty()
        ? ""
        : codec.encodePruned(state.prunedToolResults());

    jdbc.update(
        UPDATE_STATE,
        state.status(),
        state.visibleFromSeq(),
        summary,
        prune,
        prune,
        summary,
        prune,
        blankIfNull(truncate(state.lastErrorCode(), 64)),
        blankIfNull(truncate(state.lastErrorMessage(), 512)),
        state.status(),
        sessionId
    );
  }

  private long currentRevision(String sessionId) {
    List<Long> revisions = jdbc.query(
        "SELECT revision FROM agent_sessions WHERE session_key = ?",
        (resultSet, rowNum) -> resultSet.getLong("revision"),
        sessionId
    );

    if (revisions.isEmpty()) {
      LOG.log(System.Logger.Level.WARNING,
          "Session " + sessionId + " disappeared before the revision check");
      return -1;
    }

    return revisions.get(0);
  }

  private SessionRow mapSession(ResultSet resultSet, int rowNum) throws SQLException {
    return new SessionRow(
        resultSet.getLong("id"),
        resultSet.getLong("revision"),
        resultSet.getString("status"),
        resultSet.getInt("visible_from_seq"),
        resultSet.getString("compaction_summary"),
        resultSet.getString("prune_json"),
        resultSet.getString("last_error_code"),
        resultSet.getString("last_error_message")
    );
  }

  private SessionEvent mapEvent(ResultSet resultSet) throws SQLException {
    Timestamp createdAt = resultSet.getTimestamp("created_at");

    return codec.readEvent(
        (int) resultSet.getLong("seq"),
        resultSet.getString("event_type"),
        resultSet.getString("payload_json"),
        createdAt == null ? Instant.now() : createdAt.toInstant()
    );
  }

  /** 一条会话行的只读视图。 */
  private record SessionRow(
      long id,
      long revision,
      String status,
      int visibleFromSeq,
      String compactionSummary,
      String pruneJson,
      String lastErrorCode,
      String lastErrorMessage
  ) {

    private SessionState state(SessionEventCodec codec) {
      Map<Integer, String> pruned = codec.decodePruned(pruneJson);

      return new SessionState(
          status == null || status.isBlank() ? SessionState.STATUS_ACTIVE : status,
          revision,
          Math.max(visibleFromSeq, 0),
          compactionSummary,
          pruned,
          lastErrorCode,
          lastErrorMessage
      );
    }
  }

  /** 本批事件中出现的最大轮次编号，用于推进 turn_count。 */
  private static int maxTurn(List<SessionEvent> events) {
    int max = 0;

    for (SessionEvent event : events) {
      Integer turn = turnOf(event.data());

      if (turn != null) {
        max = Math.max(max, turn);
      }
    }

    return max;
  }

  /** 新一轮开始后记录当前轮次；本轮结束时清零。 */
  private static int currentTurn(List<SessionEvent> events) {
    SessionEventData last = events.get(events.size() - 1).data();

    if (last instanceof SessionEventData.TurnStart start) {
      return (int) start.turn();
    }
    if (last instanceof SessionEventData.TurnEnd) {
      return 0;
    }

    return -1;
  }

  /** 会话状态只在本轮开始与结束时变化，其他事件返回 null 表示保持原样。 */
  private static String statusOf(SessionEventData data) {
    if (data instanceof SessionEventData.TurnStart) {
      return SessionState.STATUS_ACTIVE;
    }

    if (data instanceof SessionEventData.TurnEnd end) {
      TurnEndReason reason = end.reason();

      if (reason instanceof TurnEndReason.Completed || reason instanceof TurnEndReason.MaxTokens) {
        return SessionState.STATUS_COMPLETED;
      }
      if (reason instanceof TurnEndReason.Aborted) {
        return SessionState.STATUS_ABORTED;
      }
      if (reason instanceof TurnEndReason.Interrupted) {
        return SessionState.STATUS_INTERRUPTED;
      }
      return SessionState.STATUS_FAILED;
    }

    return null;
  }

  /** 只取助手文本作为列表页预览，避免把工具结果写进会话列表。 */
  private static String previewOf(SessionEventData data) {
    if (!(data instanceof SessionEventData.AssistantMessage assistant)) {
      return null;
    }

    StringBuilder text = new StringBuilder();

    assistant.message().content().forEach(block -> {
      if (block instanceof com.labelhub.agent.zfr.runtime.llm.TextBlock blockText) {
        if (text.length() > 0) {
          text.append('\n');
        }
        text.append(blockText.text());
      }
    });

    String preview = text.toString().strip();

    if (preview.isEmpty()) {
      return null;
    }

    return preview.length() <= PREVIEW_LENGTH
        ? preview
        : preview.substring(0, PREVIEW_LENGTH) + "...";
  }

  private static Integer turnOf(SessionEventData data) {
    if (data instanceof SessionEventData.TurnStart event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.TurnEnd event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.StepStart event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.StepEnd event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.ModelRequestError event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.ModelUsage event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.SubagentNotice event) return (int) event.turn();
    if (data instanceof SessionEventData.SubagentUsage event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.ContextCompaction event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.AssistantMessage event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.ToolCall event) {
      return (int) event.turn();
    }
    if (data instanceof SessionEventData.ToolResult event) {
      return (int) event.turn();
    }

    return null;
  }

  private static Integer stepOf(SessionEventData data) {
    if (data instanceof SessionEventData.StepStart event) {
      return (int) event.step();
    }
    if (data instanceof SessionEventData.StepEnd event) {
      return (int) event.step();
    }
    if (data instanceof SessionEventData.ModelRequestError event) {
      return (int) event.step();
    }
    if (data instanceof SessionEventData.ModelUsage event) {
      return (int) event.step();
    }
    if (data instanceof SessionEventData.SubagentNotice event) return (int) event.step();
    if (data instanceof SessionEventData.SubagentUsage event) {
      return (int) event.step();
    }
    if (data instanceof SessionEventData.ContextCompaction event) {
      return (int) event.step();
    }
    if (data instanceof SessionEventData.AssistantMessage event) {
      return (int) event.step();
    }
    if (data instanceof SessionEventData.ToolCall event) {
      return (int) event.step();
    }
    if (data instanceof SessionEventData.ToolResult event) {
      return (int) event.step();
    }

    return null;
  }

  private static String blankIfNull(String value) {
    return value == null ? "" : value;
  }

  /** 列宽是硬约束，超长直接截断，避免一条过长的错误信息把整个会话写入拖坏。 */
  private static String truncate(String value, int max) {
    if (value == null || value.length() <= max) {
      return value;
    }

    return value.substring(0, max);
  }
}
