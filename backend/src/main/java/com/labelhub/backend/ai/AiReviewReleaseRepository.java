package com.labelhub.backend.ai;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 发布门禁只读评测运行与冻结 manifest；不修改 AiReviewEvalRepository 既有职责。 */
@Repository
public class AiReviewReleaseRepository {

  private final JdbcTemplate jdbcTemplate;

  public AiReviewReleaseRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Optional<ReleaseRunRecord> findReleaseRun(long runId) {
    return jdbcTemplate.query(
        """
        SELECT
          r.id,
          r.rule_id,
          r.baseline_version,
          r.candidate_version,
          r.task_id,
          r.status,
          r.total_items,
          r.completed_items,
          r.failed_items,
          CAST(r.evaluation_context_json AS CHAR) AS evaluation_context_json
        FROM ai_review_eval_runs r
        WHERE r.id = ?
        """,
        (rs, rowNum) -> new ReleaseRunRecord(
            rs.getLong("id"),
            rs.getLong("rule_id"),
            rs.getInt("baseline_version"),
            rs.getInt("candidate_version"),
            rs.getLong("task_id"),
            rs.getString("status"),
            rs.getInt("total_items"),
            rs.getInt("completed_items"),
            rs.getInt("failed_items"),
            rs.getString("evaluation_context_json")),
        runId)
        .stream()
        .findFirst();
  }

  public record ReleaseRunRecord(
      long id,
      long ruleId,
      int baselineVersion,
      int candidateVersion,
      long taskId,
      String status,
      int totalItems,
      int completedItems,
      int failedItems,
      String evaluationContextJson) {}
}
