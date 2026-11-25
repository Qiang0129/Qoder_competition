package com.labelhub.backend.ai;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 人工反馈监督样本库读写。
 *
 * <p>样本在人工审核原事务内采集：正文（答案 / AI 结果 / 输入 / 裁决）为不可变冻结副本，
 * 仅 dataset_role 可更新。查询按 annotationId/reviewerId/roundNo 定位刚写入的 human_review，
 * 并只关联 result_created_at 早于人工审核时刻的成功 AI 结果，避免把后来产生的结果关联到早先裁决。
 */
@Repository
public class AiReviewFeedbackRepository {

  private static final String ROLE_TRAINING = "training";
  private static final String ROLE_GOLD = "gold";
  private static final String ROLE_EXCLUDED = "excluded";

  private final JdbcTemplate jdbcTemplate;

  public AiReviewFeedbackRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  /** 按 annotation/reviewer/round 精确定位刚生成的人工审核记录。 */
  public Optional<HumanReviewRecord> findHumanReview(long annotationId, long reviewerId, int roundNo) {
    return jdbcTemplate.query(
        """
        SELECT
          hr.id,
          hr.annotation_id,
          hr.reviewer_id,
          hr.round_no,
          hr.decision,
          hr.reason,
          CAST(hr.diff_json AS CHAR) AS diff_json,
          hr.created_at
        FROM human_reviews hr
        WHERE hr.annotation_id = ?
          AND hr.reviewer_id = ?
          AND hr.round_no = ?
        ORDER BY hr.id DESC
        LIMIT 1
        """,
        (rs, rowNum) -> new HumanReviewRecord(
            rs.getLong("id"),
            rs.getLong("annotation_id"),
            rs.getLong("reviewer_id"),
            rs.getInt("round_no"),
            rs.getString("decision"),
            rs.getString("reason"),
            rs.getString("diff_json"),
            toLocalDateTime(rs.getTimestamp("created_at"))),
        annotationId,
        reviewerId,
        roundNo)
        .stream()
        .findFirst();
  }

  /**
   * 关联人工审核创建时刻之前已出结论的最近一次成功 AI 结果。
   * 条件 aj.result_created_at &lt;= ? 确保不把后续产生的 AI job 关联到早先裁决。
   */
  public Optional<SampleAiResultRecord> findAiResultForHumanReview(long annotationId, LocalDateTime humanReviewedAt) {
    return jdbcTemplate.query(
        """
        SELECT
          aj.id AS job_id,
          aj.annotation_id,
          aj.rule_id,
          CAST(aj.rule_snapshot_json AS CHAR) AS rule_snapshot_json,
          aj.decision,
          aj.total_score,
          CAST(aj.scores_json AS CHAR) AS scores_json,
          aj.comment,
          CAST(aj.risk_flags_json AS CHAR) AS risk_flags_json,
          CAST(aj.evidence_json AS CHAR) AS evidence_json,
          CAST(aj.field_issues_json AS CHAR) AS field_issues_json,
          aj.model_name,
          CAST(aj.execution_snapshot_json AS CHAR) AS execution_snapshot_json,
          aj.result_created_at
        FROM ai_review_jobs aj
        WHERE aj.annotation_id = ?
          AND aj.status = 'succeeded'
          AND aj.decision IS NOT NULL
          AND aj.result_created_at IS NOT NULL
          AND aj.result_created_at <= ?
        ORDER BY aj.result_created_at DESC, aj.id DESC
        LIMIT 1
        """,
        (rs, rowNum) -> new SampleAiResultRecord(
            rs.getLong("job_id"),
            rs.getLong("annotation_id"),
            toLong(rs.getObject("rule_id")),
            rs.getString("rule_snapshot_json"),
            rs.getString("decision"),
            toDouble(rs.getObject("total_score")),
            rs.getString("scores_json"),
            rs.getString("comment"),
            rs.getString("risk_flags_json"),
            rs.getString("evidence_json"),
            rs.getString("field_issues_json"),
            rs.getString("model_name"),
            rs.getString("execution_snapshot_json"),
            toLocalDateTime(rs.getTimestamp("result_created_at"))),
        annotationId,
        Timestamp.valueOf(humanReviewedAt))
        .stream()
        .findFirst();
  }

  /**
   * ON DUPLICATE KEY UPDATE 仅对唯一 human_review_id 幂等：重复采集不修改不可变正文，
   * 也不覆盖 dataset_role（已标记 gold 的样本不会被后续采集拉回 training）。
   */
  public void insertSample(
      long humanReviewId,
      long annotationId,
      long assignmentId,
      long itemId,
      long taskId,
      Long sourceJobId,
      Long ruleId,
      Integer ruleVersion,
      String humanDecision,
      String reason,
      String errorTypesJson,
      String originalAnswerJson,
      String correctedAnswerJson,
      String fieldChangesJson,
      String inputSnapshotJson,
      String aiResultSnapshotJson,
      String inputSource) {
    jdbcTemplate.update(
        """
        INSERT INTO ai_review_feedback_samples
          (human_review_id, annotation_id, assignment_id, item_id, task_id,
           source_job_id, rule_id, rule_version, human_decision, reason,
           error_types_json, original_answer_json, corrected_answer_json, field_changes_json,
           input_snapshot_json, ai_result_snapshot_json, input_source, dataset_role)
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?,
                CAST(? AS JSON), CAST(? AS JSON), CAST(? AS JSON), CAST(? AS JSON),
                CAST(? AS JSON), CAST(? AS JSON), ?, 'training')
        ON DUPLICATE KEY UPDATE
          human_review_id = VALUES (human_review_id)
        """,
        humanReviewId,
        annotationId,
        assignmentId,
        itemId,
        taskId,
        sourceJobId,
        ruleId,
        ruleVersion,
        humanDecision,
        reason,
        errorTypesJson,
        originalAnswerJson,
        correctedAnswerJson,
        fieldChangesJson,
        inputSnapshotJson,
        aiResultSnapshotJson,
        inputSource);
  }

  /**
   * 用途标记前的单行行锁：在事务内先锁定 dataset_role 再判断迁移合法性，
   * 防止两个并发请求同时把同一行判成非 gold 并互相覆盖。
   */
  public Optional<String> lockRole(long sampleId) {
    List<String> roles = jdbcTemplate.query(
        "SELECT dataset_role FROM ai_review_feedback_samples WHERE id = ? FOR UPDATE",
        (rs, rowNum) -> rs.getString("dataset_role"),
        sampleId);
    return roles.isEmpty() ? Optional.empty() : Optional.ofNullable(roles.getFirst());
  }

  /** Owner 分页列表：只取摘要列，不加载监督正文全文。 */
  public List<FeedbackSampleRecord> listSamples(
      Long taskId,
      String errorType,
      String role,
      int limit,
      long offset) {
    List<Object> args = new ArrayList<>();
    String filters = "";
    if (taskId != null) {
      filters += " AND s.task_id = ?";
      args.add(taskId);
    }
    if (role != null) {
      filters += " AND s.dataset_role = ?";
      args.add(role);
    }
    if (errorType != null) {
      // JSON_CONTAINS 对纯占位符参数绑定，不拼用户值。
      filters += " AND JSON_CONTAINS(CAST(s.error_types_json AS CHAR), CAST(? AS JSON))";
      args.add("\"" + errorType + "\"");
    }
    args.add(limit);
    args.add(offset);
    // MySQL 8.0.12 不支持 CAST AS DOUBLE；DECIMAL 仍可通过 Number.doubleValue() 映射响应。
    String sql = """
        SELECT
          s.id,
          s.human_review_id,
          s.annotation_id,
          s.assignment_id,
          s.item_id,
          s.task_id,
          t.title AS task_title,
          s.source_job_id,
          s.rule_id,
          s.rule_version,
          r.name AS rule_name,
          s.human_decision,
          s.reason,
          CAST(s.error_types_json AS CHAR) AS error_types_json,
          s.input_source,
          s.dataset_role,
          JSON_UNQUOTE(JSON_EXTRACT(s.ai_result_snapshot_json, '$.decision')) AS ai_decision,
          CAST(JSON_EXTRACT(s.ai_result_snapshot_json, '$.totalScore') AS DECIMAL(10,4)) AS ai_total_score,
          s.created_at
        FROM ai_review_feedback_samples s
        JOIN tasks t ON t.id = s.task_id
        LEFT JOIN ai_review_rules r ON r.id = s.rule_id
        WHERE t.deleted_at IS NULL
        """ + filters + """
        ORDER BY s.created_at DESC, s.id DESC
        LIMIT ? OFFSET ?
        """;
    return jdbcTemplate.query(sql, this::mapSummary, args.toArray());
  }

  public long countSamples(Long taskId, String errorType, String role) {
    List<Object> args = new ArrayList<>();
    String filters = "";
    if (taskId != null) {
      filters += " AND s.task_id = ?";
      args.add(taskId);
    }
    if (role != null) {
      filters += " AND s.dataset_role = ?";
      args.add(role);
    }
    if (errorType != null) {
      filters += " AND JSON_CONTAINS(CAST(s.error_types_json AS CHAR), CAST(? AS JSON))";
      args.add("\"" + errorType + "\"");
    }
    String sql = """
        SELECT COUNT(*)
        FROM ai_review_feedback_samples s
        JOIN tasks t ON t.id = s.task_id
        WHERE t.deleted_at IS NULL
        """ + filters;
    Long count = jdbcTemplate.queryForObject(sql, Long.class, args.toArray());
    return count == null ? 0L : count;
  }

  public Optional<FeedbackSampleDetailRecord> findSample(long sampleId) {
    return jdbcTemplate.query(
        """
        SELECT
          s.id,
          s.human_review_id,
          s.annotation_id,
          s.assignment_id,
          s.item_id,
          s.task_id,
          t.title AS task_title,
          s.source_job_id,
          s.rule_id,
          s.rule_version,
          r.name AS rule_name,
          s.human_decision,
          s.reason,
          CAST(s.error_types_json AS CHAR) AS error_types_json,
          CAST(s.original_answer_json AS CHAR) AS original_answer_json,
          CAST(s.corrected_answer_json AS CHAR) AS corrected_answer_json,
          CAST(s.field_changes_json AS CHAR) AS field_changes_json,
          CAST(s.input_snapshot_json AS CHAR) AS input_snapshot_json,
          CAST(s.ai_result_snapshot_json AS CHAR) AS ai_result_snapshot_json,
          s.input_source,
          s.dataset_role,
          s.created_at,
          hr.round_no,
          reviewer.name AS reviewer_name,
          labeler.name AS labeler_name
        FROM ai_review_feedback_samples s
        JOIN tasks t ON t.id = s.task_id
        LEFT JOIN ai_review_rules r ON r.id = s.rule_id
        LEFT JOIN human_reviews hr ON hr.id = s.human_review_id
        LEFT JOIN users reviewer ON reviewer.id = hr.reviewer_id
        LEFT JOIN annotations an ON an.id = s.annotation_id
        LEFT JOIN assignments a ON a.id = s.assignment_id
        LEFT JOIN users labeler ON labeler.id = a.labeler_id
        WHERE s.id = ?
          AND t.deleted_at IS NULL
        """,
        this::mapDetail,
        sampleId)
        .stream()
        .findFirst();
  }

  /**
   * 用途标记的条件更新：gold 只允许保持 gold，training/excluded 之间可互换或转 gold。
   * 返回 0 行表示不存在或当前已是 gold，由调用方区分。
   */
  public int updateRole(long sampleId, String role) {
    if (ROLE_GOLD.equals(role)) {
      return jdbcTemplate.update(
          """
          UPDATE ai_review_feedback_samples
          SET dataset_role = 'gold'
          WHERE id = ? AND dataset_role <> 'gold'
          """,
          sampleId);
    }
    String target = ROLE_TRAINING.equals(role) ? ROLE_TRAINING : ROLE_EXCLUDED;
    return jdbcTemplate.update(
        """
        UPDATE ai_review_feedback_samples
        SET dataset_role = ?
        WHERE id = ? AND dataset_role <> 'gold'
        """,
        target,
        sampleId);
  }

  private FeedbackSampleRecord mapSummary(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
    return new FeedbackSampleRecord(
        rs.getLong("id"),
        rs.getLong("human_review_id"),
        rs.getLong("annotation_id"),
        rs.getLong("assignment_id"),
        rs.getLong("item_id"),
        rs.getLong("task_id"),
        rs.getString("task_title"),
        toLong(rs.getObject("source_job_id")),
        toLong(rs.getObject("rule_id")),
        toInteger(rs.getObject("rule_version")),
        rs.getString("rule_name"),
        rs.getString("human_decision"),
        rs.getString("reason"),
        rs.getString("error_types_json"),
        rs.getString("input_source"),
        rs.getString("dataset_role"),
        rs.getString("ai_decision"),
        toDouble(rs.getObject("ai_total_score")),
        toLocalDateTime(rs.getTimestamp("created_at")));
  }

  private FeedbackSampleDetailRecord mapDetail(java.sql.ResultSet rs, int rowNum) throws java.sql.SQLException {
    return new FeedbackSampleDetailRecord(
        rs.getLong("id"),
        rs.getLong("human_review_id"),
        rs.getLong("annotation_id"),
        rs.getLong("assignment_id"),
        rs.getLong("item_id"),
        rs.getLong("task_id"),
        rs.getString("task_title"),
        toLong(rs.getObject("source_job_id")),
        toLong(rs.getObject("rule_id")),
        toInteger(rs.getObject("rule_version")),
        rs.getString("rule_name"),
        rs.getString("human_decision"),
        rs.getString("reason"),
        rs.getString("error_types_json"),
        rs.getString("original_answer_json"),
        rs.getString("corrected_answer_json"),
        rs.getString("field_changes_json"),
        rs.getString("input_snapshot_json"),
        rs.getString("ai_result_snapshot_json"),
        rs.getString("input_source"),
        rs.getString("dataset_role"),
        toLocalDateTime(rs.getTimestamp("created_at")),
        toInteger(rs.getObject("round_no")),
        rs.getString("reviewer_name"),
        rs.getString("labeler_name"));
  }

  private static LocalDateTime toLocalDateTime(Timestamp timestamp) {
    return timestamp == null ? null : timestamp.toLocalDateTime();
  }

  private static Long toLong(Object value) {
    return value == null ? null : ((Number) value).longValue();
  }

  private static Integer toInteger(Object value) {
    return value == null ? null : ((Number) value).intValue();
  }

  private static Double toDouble(Object value) {
    return value == null ? null : ((Number) value).doubleValue();
  }

  /** 采集时定位到的人工审核记录，含原始 diff。 */
  public record HumanReviewRecord(
      long id,
      long annotationId,
      long reviewerId,
      int roundNo,
      String decision,
      String reason,
      String diffJson,
      LocalDateTime createdAt) {}

  /** 人工审核时刻之前已成功的 AI 结果冻结源。 */
  public record SampleAiResultRecord(
      long jobId,
      long annotationId,
      Long ruleId,
      String ruleSnapshotJson,
      String decision,
      Double totalScore,
      String scoresJson,
      String comment,
      String riskFlagsJson,
      String evidenceJson,
      String fieldIssuesJson,
      String modelName,
      String executionSnapshotJson,
      LocalDateTime resultCreatedAt) {}

  /** 列表摘要：不含监督正文全文，reason 由服务层截断。 */
  public record FeedbackSampleRecord(
      long id,
      long humanReviewId,
      long annotationId,
      long assignmentId,
      long itemId,
      long taskId,
      String taskTitle,
      Long sourceJobId,
      Long ruleId,
      Integer ruleVersion,
      String ruleName,
      String humanDecision,
      String reason,
      String errorTypesJson,
      String inputSource,
      String datasetRole,
      String aiDecision,
      Double aiTotalScore,
      LocalDateTime createdAt) {}

  /** 详情：不可变完整监督正文与 provenance。 */
  public record FeedbackSampleDetailRecord(
      long id,
      long humanReviewId,
      long annotationId,
      long assignmentId,
      long itemId,
      long taskId,
      String taskTitle,
      Long sourceJobId,
      Long ruleId,
      Integer ruleVersion,
      String ruleName,
      String humanDecision,
      String reason,
      String errorTypesJson,
      String originalAnswerJson,
      String correctedAnswerJson,
      String fieldChangesJson,
      String inputSnapshotJson,
      String aiResultSnapshotJson,
      String inputSource,
      String datasetRole,
      LocalDateTime createdAt,
      Integer roundNo,
      String reviewerName,
      String labelerName) {}
}
