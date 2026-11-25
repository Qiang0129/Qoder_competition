package com.labelhub.backend.annotation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 标注助手会话的持久化读写。
 *
 * 会话以标注员为归属：同一标注员在不同作业上的提问落在同一条会话里，
 * 因此 assignment_id 等作业列不再写入，作业信息只作为每轮上下文进入模型。
 * 写入事件的职责在 agent_zfr，这里只读事件并把消息投影成前端视图。
 */
@Repository
public class LabelerAssistantConversationRepository {

  /** 会话来源标识，与 agent_zfr 写入时使用的 agent_code 保持一致。 */
  static final String AGENT_CODE = "labeler-assistant";

  /** 一次最多返回的历史消息条数，避免超长会话把响应撑大。 */
  private static final int MAX_MESSAGES = 200;

  /** 会话列表一次最多返回的条数。 */
  private static final int MAX_CONVERSATIONS = 20;

  /** 工具卡片只展示摘要，事件日志里的完整内容不给前端。 */
  private static final int MAX_TOOL_ARGUMENT_LENGTH = 300;
  private static final int MAX_TOOL_RESULT_LENGTH = 400;

  private static final String SELECT_COLUMNS = """
      SELECT id, session_key, title, status, last_message_preview, visible_from_seq,
             last_event_at, created_at, updated_at
        FROM agent_sessions
      """;

  private static final String SELECT_LATEST = SELECT_COLUMNS + """
       WHERE labeler_id = ?
         AND agent_code = ?
         AND status <> 'deleted'
       ORDER BY COALESCE(last_event_at, created_at) DESC, id DESC
       LIMIT 1
      """;

  private static final String SELECT_BY_KEY = SELECT_COLUMNS + """
       WHERE session_key = ?
         AND labeler_id = ?
         AND agent_code = ?
         AND status <> 'deleted'
      """;

  private static final String INSERT_SESSION = """
      INSERT INTO agent_sessions
             (session_key, agent_code, labeler_id, status, revision, turn_count, title)
      VALUES (?, ?, ?, 'active', 0, 0, ?)
      """;

  /**
   * 会话列表：只列已产生消息的会话，空会话不占一行。
   *
   * 会话表的 title 列不写入，列表标题取首个提问的前几个字，方便标注员辨认。
   */
  private static final String SELECT_RECENT = """
      SELECT s.session_key, s.title, s.status, s.last_message_preview, s.turn_count,
             COALESCE(s.last_event_at, s.created_at) AS activity_at,
             (SELECT JSON_UNQUOTE(JSON_EXTRACT(e.payload_json, '$.message.content[0].text'))
                FROM agent_session_events e
               WHERE e.session_id = s.id
                 AND e.event_type = 'user/message'
               ORDER BY e.seq
               LIMIT 1) AS first_user_text
        FROM agent_sessions s
       WHERE s.labeler_id = ?
         AND s.agent_code = ?
         AND s.status <> 'deleted'
         AND s.revision > 0
       ORDER BY activity_at DESC, s.id DESC
       LIMIT ?
      """;

  /**
   * 取用户、助手消息与工具事件，取最近 MAX_MESSAGES 条后按时间正序返回。
   *
   * 被压缩的事件不再进入模型历史，这里同样从 visible_from_seq 开始取，
   * 避免前端看到模型已经忘掉的旧内容。工具事件按 callId 合并由前端完成：
   * 同一次调用会有 tool/call 与 tool/result 两条事件。
   */
  private static final String SELECT_MESSAGES = """
      SELECT event_type, payload_json, created_at
        FROM (SELECT seq, event_type, payload_json, created_at
                FROM agent_session_events
               WHERE session_id = ?
                 AND event_type IN ('user/message', 'assistant/message', 'tool/call', 'tool/result', 'subagent/notice')
                 AND seq >= ?
               ORDER BY seq DESC
               LIMIT ?) AS recent
       ORDER BY seq
      """;

  /**
   * 历史检索：按关键词在对话事件里找命中的会话。
   *
   * 刻意不过滤 visible_from_seq：被压缩掉的原文仍在事件表里，
   * 标注员问「上次怎么判断的」时应该能搜到。每会话只取一条命中，
   * 去重交给服务层，所以这里多取候选。
   */
  private static final String SEARCH_HISTORY = """
      SELECT s.session_key, s.title, e.seq, e.event_type, e.created_at, e.payload_json
        FROM agent_session_events e
        JOIN agent_sessions s ON s.id = e.session_id
       WHERE s.labeler_id = ?
         AND s.agent_code = ?
         AND s.status <> 'deleted'
         AND s.session_key <> ?
         AND e.event_type IN ('user/message', 'assistant/message')
         AND e.payload_json LIKE ?
       ORDER BY e.created_at DESC, e.seq DESC
       LIMIT ?
      """;

  /** 读取单条历史事件原文；同样不限 visible_from_seq。 */
  private static final String SELECT_HISTORY_EVENT = """
      SELECT s.session_key, e.seq, e.event_type, e.created_at, e.payload_json
        FROM agent_session_events e
        JOIN agent_sessions s ON s.id = e.session_id
       WHERE s.labeler_id = ?
         AND s.agent_code = ?
         AND s.status <> 'deleted'
         AND s.session_key = ?
         AND e.seq = ?
       LIMIT 1
      """;

  private final JdbcTemplate jdbcTemplate;
  private final ObjectMapper objectMapper;

  public LabelerAssistantConversationRepository(
      JdbcTemplate jdbcTemplate,
      ObjectMapper objectMapper) {
    this.jdbcTemplate = jdbcTemplate;
    this.objectMapper = objectMapper;
  }

  Optional<SessionRow> findLatest(long labelerId) {
    List<SessionRow> rows = jdbcTemplate.query(
        SELECT_LATEST, this::mapSession, labelerId, AGENT_CODE);
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  Optional<SessionRow> findByKey(String sessionKey, long labelerId) {
    List<SessionRow> rows = jdbcTemplate.query(
        SELECT_BY_KEY, this::mapSession, sessionKey, labelerId, AGENT_CODE);
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  /** 保留事件用于追溯；条件更新同时防止其他窗口在生成期间删除会话。 */
  int markDeleted(String sessionKey, long labelerId) {
    return jdbcTemplate.update("""
        UPDATE agent_sessions
        SET status = 'deleted', updated_at = CURRENT_TIMESTAMP
        WHERE session_key = ? AND labeler_id = ? AND agent_code = ?
          AND status <> 'deleted'
          AND (status <> 'active' OR revision = 0)
        """, sessionKey, labelerId, AGENT_CODE);
  }

  List<SessionSummaryRow> findRecent(long labelerId) {
    return jdbcTemplate.query(
        SELECT_RECENT,
        (resultSet, rowNum) -> new SessionSummaryRow(
            resultSet.getString("session_key"),
            resultSet.getString("title"),
            resultSet.getString("status"),
            resultSet.getString("last_message_preview"),
            resultSet.getInt("turn_count"),
            toLocalDateTime(resultSet.getTimestamp("activity_at")),
            resultSet.getString("first_user_text")),
        labelerId,
        AGENT_CODE,
        MAX_CONVERSATIONS);
  }

  /**
   * 新建一条空会话。
   *
   * revision 保持 0，agent_zfr 首次追加事件时以 0 作为期望版本号，
   * 与它自己的乐观锁语义一致。
   */
  void create(long labelerId, String sessionKey, String title) {
    jdbcTemplate.update(INSERT_SESSION, sessionKey, AGENT_CODE, labelerId, title);
  }

  List<ConversationMessage> findMessages(long sessionId, int visibleFromSeq) {
    return jdbcTemplate.query(
        SELECT_MESSAGES,
        (resultSet, rowNum) -> toMessage(
            resultSet.getString("event_type"),
            resultSet.getString("payload_json"),
            toLocalDateTime(resultSet.getTimestamp("created_at"))),
        sessionId,
        Math.max(visibleFromSeq, 0),
        MAX_MESSAGES);
  }

  List<HistoryHitRow> searchHistory(
      long labelerId,
      String excludeSessionKey,
      String pattern,
      int limit
  ) {
    return jdbcTemplate.query(
        SEARCH_HISTORY,
        (resultSet, rowNum) -> new HistoryHitRow(
            resultSet.getString("session_key"),
            resultSet.getString("title"),
            resultSet.getLong("seq"),
            resultSet.getString("event_type"),
            toLocalDateTime(resultSet.getTimestamp("created_at")),
            resultSet.getString("payload_json")),
        labelerId,
        AGENT_CODE,
        excludeSessionKey == null ? "" : excludeSessionKey,
        pattern,
        limit);
  }

  Optional<HistoryEventRow> findHistoryEvent(long labelerId, String sessionKey, long seq) {
    List<HistoryEventRow> rows = jdbcTemplate.query(
        SELECT_HISTORY_EVENT,
        (resultSet, rowNum) -> new HistoryEventRow(
            resultSet.getString("session_key"),
            resultSet.getLong("seq"),
            resultSet.getString("event_type"),
            toLocalDateTime(resultSet.getTimestamp("created_at")),
            resultSet.getString("payload_json")),
        labelerId,
        AGENT_CODE,
        sessionKey,
        seq);
    return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
  }

  /** 把一条事件投影成前端可渲染的一行；工具事件保留 callId 供前端合并。 */
  private ConversationMessage toMessage(
      String eventType,
      String payload,
      LocalDateTime createdAt
  ) {
    if ("subagent/notice".equals(eventType)) {
      JsonNode notice = readTree(payload);
      return new ConversationMessage("assistant", "子任务通知 · " + notice.path("profile").asText()
          + " · " + notice.path("status").asText() + "\n" + notice.path("result").asText(),
          createdAt, null, null, false);
    }
    if ("tool/call".equals(eventType)) {
      JsonNode call = readTree(payload).path("call");
      return new ConversationMessage(
          "tool",
          truncate(call.path("arguments").asText(""), MAX_TOOL_ARGUMENT_LENGTH),
          createdAt,
          call.path("id").asText(null),
          call.path("name").asText(null),
          false);
    }

    if ("tool/result".equals(eventType)) {
      JsonNode message = readTree(payload).path("message");
      return new ConversationMessage(
          "tool",
          truncate(extractText(payload), MAX_TOOL_RESULT_LENGTH),
          createdAt,
          message.path("toolCallId").asText(null),
          message.path("source").path("name").asText(null),
          message.path("isError").asBoolean(false));
    }

    return new ConversationMessage(
        "assistant/message".equals(eventType) ? "assistant" : "user",
        extractText(payload),
        createdAt,
        null,
        null,
        false);
  }

  private JsonNode readTree(String payload) {
    if (payload == null || payload.isBlank()) {
      return objectMapper.createObjectNode();
    }

    try {
      return objectMapper.readTree(payload);
    } catch (JsonProcessingException exception) {
      return objectMapper.createObjectNode();
    }
  }

  private static String truncate(String value, int maxLength) {
    if (value == null) {
      return "";
    }

    return value.length() <= maxLength ? value : value.substring(0, maxLength) + "…";
  }

  private SessionRow mapSession(ResultSet resultSet, int rowNum) throws SQLException {
    return new SessionRow(
        resultSet.getLong("id"),
        resultSet.getString("session_key"),
        resultSet.getString("title"),
        resultSet.getString("status"),
        resultSet.getString("last_message_preview"),
        resultSet.getInt("visible_from_seq"),
        toLocalDateTime(resultSet.getTimestamp("last_event_at")),
        toLocalDateTime(resultSet.getTimestamp("created_at")),
        toLocalDateTime(resultSet.getTimestamp("updated_at")));
  }

  /**
   * 事件负载形如 {"message":{"content":[{"type":"text","text":"..."}]}}。
   *
   * 只拼接文本块：工具调用与推理内容不属于用户可见消息。
   */
  private String extractText(String payload) {
    if (payload == null || payload.isBlank()) {
      return "";
    }
    try {
      JsonNode content = objectMapper.readTree(payload).path("message").path("content");
      StringBuilder text = new StringBuilder();
      for (JsonNode block : content) {
        if (!"text".equals(block.path("type").asText())) {
          continue;
        }
        String value = block.path("text").asText("");
        if (value.isBlank()) {
          continue;
        }
        if (text.length() > 0) {
          text.append('\n');
        }
        text.append(value);
      }
      return text.toString();
    } catch (JsonProcessingException exception) {
      return "";
    }
  }

  private LocalDateTime toLocalDateTime(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toLocalDateTime();
  }

  /** 一条会话行的只读视图。 */
  record SessionRow(
      long id,
      String sessionKey,
      String title,
      String status,
      String lastMessagePreview,
      int visibleFromSeq,
      LocalDateTime lastEventAt,
      LocalDateTime createdAt,
      LocalDateTime updatedAt) {}

  /** 从事件负载投影出的一条用户可见消息；工具事件带 callId 与工具名。 */
  record ConversationMessage(
      String role,
      String content,
      LocalDateTime createdAt,
      String callId,
      String name,
      boolean error) {}

  /** 会话列表中的一行。 */
  record SessionSummaryRow(
      String sessionKey,
      String title,
      String status,
      String lastMessagePreview,
      int turnCount,
      LocalDateTime activityAt,
      String firstUserText) {}

  /** 历史检索命中的一条事件。 */
  record HistoryHitRow(
      String sessionKey,
      String title,
      long seq,
      String eventType,
      LocalDateTime createdAt,
      String payload) {}

  /** 按会话键 + seq 读到的历史事件原文。 */
  record HistoryEventRow(
      String sessionKey,
      long seq,
      String eventType,
      LocalDateTime createdAt,
      String payload) {}
}
