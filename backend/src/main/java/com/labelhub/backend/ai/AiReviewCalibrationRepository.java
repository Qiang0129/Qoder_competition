package com.labelhub.backend.ai;

import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 校准专用只读查询，读取最新一版 gold 样本快照；所有条件均参数化，禁止拼接用户输入。
 */
@Repository
public class AiReviewCalibrationRepository {

  static final int MAX_SAMPLES = 500;

  private final JdbcTemplate jdbcTemplate;

  public AiReviewCalibrationRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public List<GoldSampleRecord> findGoldSamples(long taskId, long ruleId, int ruleVersion) {
    return jdbcTemplate.query(
        """
        SELECT
          s.id,
          s.human_decision,
          CAST(s.input_snapshot_json AS CHAR) AS input_snapshot_json,
          CAST(s.ai_result_snapshot_json AS CHAR) AS ai_result_snapshot_json
        FROM ai_review_feedback_samples s
        WHERE s.task_id = ?
          AND s.rule_id = ?
          AND s.rule_version = ?
          AND s.dataset_role = 'gold'
          AND s.id = (
            SELECT MAX(latest.id)
            FROM ai_review_feedback_samples latest
            WHERE latest.item_id = s.item_id
              AND latest.task_id = s.task_id
              AND latest.rule_id = s.rule_id
              AND latest.rule_version = s.rule_version
              AND latest.dataset_role = 'gold'
          )
        ORDER BY s.id ASC
        LIMIT ?
        """,
        this::mapGoldSample,
        taskId,
        ruleId,
        ruleVersion,
        MAX_SAMPLES);
  }

  private GoldSampleRecord mapGoldSample(java.sql.ResultSet rs, int rowNum)
      throws java.sql.SQLException {
    return new GoldSampleRecord(
        rs.getLong("id"),
        rs.getString("human_decision"),
        rs.getString("input_snapshot_json"),
        rs.getString("ai_result_snapshot_json"));
  }

  public record GoldSampleRecord(
      long id,
      String humanDecision,
      String inputSnapshotJson,
      String aiResultSnapshotJson) {}
}
