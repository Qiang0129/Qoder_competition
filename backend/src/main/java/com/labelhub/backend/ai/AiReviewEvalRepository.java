package com.labelhub.backend.ai;

import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/** 离线 A/B 评估表读写；与生产 ai_review_jobs 完全隔离。 */
@Repository
public class AiReviewEvalRepository {

  private final JdbcTemplate jdbcTemplate;

  public AiReviewEvalRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public List<EvalSampleRecord> listSamples(long taskId, int limit) {
    return jdbcTemplate.query(
        """
        SELECT s.annotation_id, s.item_id, s.human_decision
        FROM (
          SELECT
            an.id AS annotation_id,
            a.item_id,
            (
              SELECT hr.decision
              FROM human_reviews hr
              WHERE hr.annotation_id = an.id
              ORDER BY hr.round_no DESC, hr.id DESC
              LIMIT 1
            ) AS human_decision
          FROM assignments a
          JOIN annotations an ON an.id = (
            SELECT latest.id
            FROM annotations latest
            WHERE latest.assignment_id = a.id
              AND latest.status <> 'voided'
            ORDER BY latest.revision_no DESC, latest.id DESC
            LIMIT 1
          )
          JOIN tasks t ON t.id = a.task_id
          WHERE a.task_id = ?
            AND a.status <> 'voided'
            AND an.status <> 'voided'
            AND t.deleted_at IS NULL
        ) s
        ORDER BY CASE WHEN s.human_decision IS NULL THEN 1 ELSE 0 END, s.annotation_id
        LIMIT ?
        """,
        (rs, rowNum) -> new EvalSampleRecord(
            rs.getLong("annotation_id"),
            rs.getLong("item_id"),
            rs.getString("human_decision")),
        taskId,
        limit);
  }

  public long createRun(
      long ruleId,
      int baselineVersion,
      int candidateVersion,
      long taskId,
      int sampleLimit,
      int totalItems,
      Long createdBy) {
    KeyHolder keyHolder = new GeneratedKeyHolder();
    jdbcTemplate.update(connection -> {
      var statement = connection.prepareStatement(
          """
          INSERT INTO ai_review_eval_runs
            (rule_id, baseline_version, candidate_version, task_id, sample_limit,
             status, total_items, created_by)
          VALUES (?, ?, ?, ?, ?, 'pending', ?, ?)
          """,
          Statement.RETURN_GENERATED_KEYS);
      statement.setLong(1, ruleId);
      statement.setInt(2, baselineVersion);
      statement.setInt(3, candidateVersion);
      statement.setLong(4, taskId);
      statement.setInt(5, sampleLimit);
      statement.setInt(6, totalItems);
      if (createdBy == null) {
        statement.setNull(7, java.sql.Types.BIGINT);
      } else {
        statement.setLong(7, createdBy);
      }
      return statement;
    }, keyHolder);
    Number key = keyHolder.getKey();
    if (key == null) {
      throw new IllegalStateException("ai review eval run id is not generated");
    }
    return key.longValue();
  }

  public void createItem(long runId, long annotationId, long ruleId, int ruleVersion) {
    createItem(runId, annotationId, ruleId, ruleVersion, null);
  }

  public void createItem(
      long runId,
      long annotationId,
      long ruleId,
      int ruleVersion,
      String contextSnapshotJson) {
    jdbcTemplate.update(
        """
        INSERT INTO ai_review_eval_items
          (run_id, annotation_id, rule_id, rule_version, status, context_snapshot_json)
        VALUES (?, ?, ?, ?, 'pending', CAST(? AS JSON))
        """,
        runId, annotationId, ruleId, ruleVersion, contextSnapshotJson);
  }

  public Optional<EvalRunRecord> findRun(long runId) {
    return jdbcTemplate.query(
        """
        SELECT
          r.id,
          r.rule_id,
          r.baseline_version,
          r.candidate_version,
          r.task_id,
          t.title AS task_title,
          r.sample_limit,
          r.status,
          r.total_items,
          r.completed_items,
          r.failed_items,
          CAST(r.summary_json AS CHAR) AS summary_json,
          r.error_summary,
          u.name AS created_by_name,
          r.created_at,
          r.started_at,
          r.finished_at
        FROM ai_review_eval_runs r
        LEFT JOIN tasks t ON t.id = r.task_id
        LEFT JOIN users u ON u.id = r.created_by
        WHERE r.id = ?
        """,
        this::mapRun,
        runId)
        .stream()
        .findFirst();
  }

  public List<EvalItemRecord> listItems(long runId) {
    return jdbcTemplate.query(
        """
        SELECT
          id, annotation_id, rule_version, status, decision, total_score,
          CAST(scores_json AS CHAR) AS scores_json,
          comment,
          CAST(risk_flags_json AS CHAR) AS risk_flags_json,
          CAST(evidence_json AS CHAR) AS evidence_json,
          CAST(field_issues_json AS CHAR) AS field_issues_json,
          CAST(execution_snapshot_json AS CHAR) AS execution_snapshot_json,
          CAST(context_snapshot_json AS CHAR) AS context_snapshot_json,
          input_tokens, output_tokens, total_tokens, latency_ms, error_summary
        FROM ai_review_eval_items
        WHERE run_id = ?
        ORDER BY annotation_id, rule_version
        """,
        this::mapItem,
        runId);
  }

  public List<EvalItemRecord> listPendingItems(long runId) {
    return jdbcTemplate.query(
        """
        SELECT
          id, annotation_id, rule_version, status, decision, total_score,
          CAST(scores_json AS CHAR) AS scores_json,
          comment,
          CAST(risk_flags_json AS CHAR) AS risk_flags_json,
          CAST(evidence_json AS CHAR) AS evidence_json,
          CAST(field_issues_json AS CHAR) AS field_issues_json,
          CAST(execution_snapshot_json AS CHAR) AS execution_snapshot_json,
          CAST(context_snapshot_json AS CHAR) AS context_snapshot_json,
          input_tokens, output_tokens, total_tokens, latency_ms, error_summary
        FROM ai_review_eval_items
        WHERE run_id = ? AND status = 'pending'
        ORDER BY id
        """,
        this::mapItem,
        runId);
  }

  public int markRunRunning(long runId) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_eval_runs
        SET status = 'running',
            started_at = COALESCE(started_at, CURRENT_TIMESTAMP)
        WHERE id = ? AND status = 'pending'
        """,
        runId);
  }

  public int markItemSuccess(
      long itemId,
      String decision,
      Double totalScore,
      String scoresJson,
      String comment,
      String riskFlagsJson,
      String evidenceJson,
      String fieldIssuesJson,
      Integer inputTokens,
      Integer outputTokens,
      Integer totalTokens,
      Integer latencyMs,
      String executionSnapshotJson) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_eval_items
        SET status = 'success',
            decision = ?,
            total_score = ?,
            scores_json = CAST(? AS JSON),
            comment = ?,
            risk_flags_json = CAST(? AS JSON),
            evidence_json = CAST(? AS JSON),
            field_issues_json = CAST(? AS JSON),
            input_tokens = ?,
            output_tokens = ?,
            total_tokens = ?,
            latency_ms = ?,
            execution_snapshot_json = CAST(? AS JSON),
            error_summary = NULL
        WHERE id = ?
        """,
        decision,
        totalScore,
        scoresJson,
        comment,
        riskFlagsJson,
        evidenceJson,
        fieldIssuesJson,
        inputTokens,
        outputTokens,
        totalTokens,
        latencyMs,
        executionSnapshotJson,
        itemId);
  }

  public int markItemFailed(long itemId, String errorSummary) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_eval_items
        SET status = 'failed',
            error_summary = ?
        WHERE id = ?
        """,
        errorSummary,
        itemId);
  }

  public int advanceRun(long runId, boolean failed) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_eval_runs
        SET completed_items = completed_items + 1,
            failed_items = failed_items + ?
        WHERE id = ?
        """,
        failed ? 1 : 0,
        runId);
  }

  public int finishRun(long runId, String status, String summaryJson, String errorSummary) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_eval_runs
        SET status = ?,
            summary_json = CAST(? AS JSON),
            error_summary = ?,
            finished_at = CURRENT_TIMESTAMP
        WHERE id = ?
        """,
        status,
        summaryJson,
        errorSummary,
        runId);
  }

  public int failUnfinishedItems(long runId, String reason) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_eval_items
        SET status = 'failed',
            error_summary = ?
        WHERE run_id = ? AND status IN ('pending', 'running')
        """,
        reason,
        runId);
  }

  public int failInterruptedItems() {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_eval_items
        SET status = 'failed',
            error_summary = 'EVAL_INTERRUPTED'
        WHERE status IN ('pending', 'running')
        """);
  }

  public int failInterruptedRuns() {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_eval_runs
        SET status = 'failed',
            error_summary = COALESCE(error_summary, 'EVAL_INTERRUPTED'),
            finished_at = CURRENT_TIMESTAMP
        WHERE status IN ('pending', 'running')
        """);
  }

  public Map<Long, String> findLatestHumanDecisions(long runId) {
    Map<Long, String> decisions = new HashMap<>();
    jdbcTemplate.query(
        """
        SELECT
          ei.annotation_id,
          (
            SELECT hr.decision
            FROM human_reviews hr
            WHERE hr.annotation_id = ei.annotation_id
            ORDER BY hr.round_no DESC, hr.id DESC
            LIMIT 1
          ) AS human_decision
        FROM ai_review_eval_items ei
        WHERE ei.run_id = ?
        GROUP BY ei.annotation_id
        """,
        rs -> {
          String decision = rs.getString("human_decision");
          if (decision != null && !decision.isBlank()) {
            decisions.put(rs.getLong("annotation_id"), decision);
          }
        },
        runId);
    return decisions;
  }

  /** 读取规则已发布版本指针；null 表示尚未发布。 */
  public Integer findRulePublishedVersion(long ruleId) {
    List<Integer> versions = jdbcTemplate.query(
        """
        SELECT published_version
        FROM ai_review_rules
        WHERE id = ? AND deleted_at IS NULL
        """,
        (rs, rowNum) -> toInteger(rs.getObject("published_version")),
        ruleId);
    return versions.isEmpty() ? null : versions.get(0);
  }

  public Optional<String> findEvaluationContext(long runId) {
    return jdbcTemplate.query(
        """
        SELECT CAST(evaluation_context_json AS CHAR) AS evaluation_context_json
        FROM ai_review_eval_runs
        WHERE id = ?
        """,
        (rs, rowNum) -> rs.getString("evaluation_context_json"),
        runId)
        .stream()
        .findFirst();
  }

  public void writeEvaluationContext(long runId, String contextJson) {
    jdbcTemplate.update(
        """
        UPDATE ai_review_eval_runs
        SET evaluation_context_json = CAST(? AS JSON)
        WHERE id = ?
        """,
        contextJson,
        runId);
  }

  /** 金标样本：同 task、role=gold、同一 item 跨轮次只保留最新一例，按 id 稳定限额。 */
  public List<GoldSampleRecord> listGoldSamples(long taskId, int limit) {
    return jdbcTemplate.query(
        """
        SELECT
          s.id AS sample_id,
          s.annotation_id,
          s.item_id,
          s.human_decision,
          CAST(s.field_changes_json AS CHAR) AS field_changes_json,
          CAST(s.input_snapshot_json AS CHAR) AS input_snapshot_json,
          CAST(s.gold_labels_json AS CHAR) AS gold_labels_json
        FROM ai_review_feedback_samples s
        WHERE s.task_id = ?
          AND s.dataset_role = 'gold'
          AND s.id = (
            SELECT MAX(g.id)
            FROM ai_review_feedback_samples g
            WHERE g.task_id = s.task_id
              AND g.item_id = s.item_id
              AND g.dataset_role = 'gold'
          )
        ORDER BY s.id
        LIMIT ?
        """,
        this::mapGoldSample,
        taskId,
        limit);
  }

  public Optional<GoldSampleRecord> findGoldSample(long sampleId, long taskId) {
    return jdbcTemplate.query(
        """
        SELECT
          s.id AS sample_id,
          s.annotation_id,
          s.item_id,
          s.human_decision,
          CAST(s.field_changes_json AS CHAR) AS field_changes_json,
          CAST(s.input_snapshot_json AS CHAR) AS input_snapshot_json,
          CAST(s.gold_labels_json AS CHAR) AS gold_labels_json
        FROM ai_review_feedback_samples s
        WHERE s.id = ? AND s.task_id = ? AND s.dataset_role = 'gold'
        """,
        this::mapGoldSample,
        sampleId,
        taskId)
        .stream()
        .findFirst();
  }

  private GoldSampleRecord mapGoldSample(java.sql.ResultSet rs, int rowNum)
      throws java.sql.SQLException {
    return new GoldSampleRecord(
        rs.getLong("sample_id"),
        rs.getLong("annotation_id"),
        rs.getLong("item_id"),
        rs.getString("human_decision"),
        rs.getString("field_changes_json"),
        rs.getString("input_snapshot_json"),
        rs.getString("gold_labels_json"));
  }

  private EvalRunRecord mapRun(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
    return new EvalRunRecord(
        rs.getLong("id"),
        rs.getLong("rule_id"),
        rs.getInt("baseline_version"),
        rs.getInt("candidate_version"),
        rs.getLong("task_id"),
        rs.getString("task_title"),
        rs.getInt("sample_limit"),
        rs.getString("status"),
        rs.getInt("total_items"),
        rs.getInt("completed_items"),
        rs.getInt("failed_items"),
        rs.getString("summary_json"),
        rs.getString("error_summary"),
        rs.getString("created_by_name"),
        toLocalDateTime(rs.getTimestamp("created_at")),
        toLocalDateTime(rs.getTimestamp("started_at")),
        toLocalDateTime(rs.getTimestamp("finished_at")));
  }

  private EvalItemRecord mapItem(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
    return new EvalItemRecord(
        rs.getLong("id"),
        rs.getLong("annotation_id"),
        rs.getInt("rule_version"),
        rs.getString("status"),
        rs.getString("decision"),
        toDouble(rs.getObject("total_score")),
        rs.getString("scores_json"),
        rs.getString("comment"),
        rs.getString("risk_flags_json"),
        rs.getString("evidence_json"),
        rs.getString("field_issues_json"),
        toInteger(rs.getObject("input_tokens")),
        toInteger(rs.getObject("output_tokens")),
        toInteger(rs.getObject("total_tokens")),
        toInteger(rs.getObject("latency_ms")),
        rs.getString("error_summary"),
        rs.getString("context_snapshot_json"),
        rs.getString("execution_snapshot_json"));
  }

  private static LocalDateTime toLocalDateTime(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toLocalDateTime();
  }

  private static Double toDouble(Object value) {
    return value == null ? null : ((Number) value).doubleValue();
  }

  private static Integer toInteger(Object value) {
    return value == null ? null : ((Number) value).intValue();
  }

  public record EvalSampleRecord(long annotationId, long itemId, String humanDecision) {

    public EvalSampleRecord(long annotationId, String humanDecision) {
      this(annotationId, 0L, humanDecision);
    }
  }

  public record EvalRunRecord(
      long id,
      long ruleId,
      int baselineVersion,
      int candidateVersion,
      long taskId,
      String taskTitle,
      int sampleLimit,
      String status,
      int totalItems,
      int completedItems,
      int failedItems,
      String summaryJson,
      String errorSummary,
      String createdByName,
      LocalDateTime createdAt,
      LocalDateTime startedAt,
      LocalDateTime finishedAt) {}

  public record EvalItemRecord(
      long id,
      long annotationId,
      int ruleVersion,
      String status,
      String decision,
      Double totalScore,
      String scoresJson,
      String comment,
      String riskFlagsJson,
      String evidenceJson,
      String fieldIssuesJson,
      Integer inputTokens,
      Integer outputTokens,
      Integer totalTokens,
      Integer latencyMs,
      String errorSummary,
      String contextSnapshotJson,
      String executionSnapshotJson) {

    public EvalItemRecord(long id, long annotationId, int ruleVersion, String status,
        String decision, Double totalScore, String scoresJson, String comment,
        String riskFlagsJson, String evidenceJson, String fieldIssuesJson,
        Integer inputTokens, Integer outputTokens, Integer totalTokens, Integer latencyMs,
        String errorSummary, String executionSnapshotJson) {
      this(id, annotationId, ruleVersion, status, decision, totalScore, scoresJson, comment,
          riskFlagsJson, evidenceJson, fieldIssuesJson, inputTokens, outputTokens,
          totalTokens, latencyMs, errorSummary, null, executionSnapshotJson);
    }

    public EvalItemRecord(long id, long annotationId, int ruleVersion, String status,
        String decision, Double totalScore, String scoresJson, String comment,
        String riskFlagsJson, String evidenceJson, String fieldIssuesJson,
        Integer inputTokens, Integer outputTokens, Integer totalTokens, Integer latencyMs,
        String errorSummary) {
      this(id, annotationId, ruleVersion, status, decision, totalScore, scoresJson, comment,
          riskFlagsJson, evidenceJson, fieldIssuesJson, inputTokens, outputTokens,
          totalTokens, latencyMs, errorSummary, null, null);
    }
  }

  public record GoldSampleRecord(
      long sampleId,
      long annotationId,
      long itemId,
      String humanDecision,
      String fieldChangesJson,
      String inputSnapshotJson,
      String goldLabelsJson) {}
}
