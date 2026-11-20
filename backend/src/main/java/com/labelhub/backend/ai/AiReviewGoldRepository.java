package com.labelhub.backend.ai;

import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 反馈样本 gold 标签读写；只写 gold_labels_json，不改动不可变监督正文。
 *
 * <p>样本用途（dataset_role）在行锁下保持 gold，禁止 gold 回流 training/excluded。
 */
@Repository
public class AiReviewGoldRepository {

  private final JdbcTemplate jdbcTemplate;

  public AiReviewGoldRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public Optional<GoldSampleRecord> lockSampleForUpdate(long sampleId) {
    return jdbcTemplate.query(
        """
        SELECT
          id,
          dataset_role,
          rule_id,
          rule_version,
          CAST(input_snapshot_json AS CHAR) AS input_snapshot_json
        FROM ai_review_feedback_samples
        WHERE id = ?
        FOR UPDATE
        """,
        (rs, rowNum) -> new GoldSampleRecord(
            rs.getLong("id"),
            rs.getString("dataset_role"),
            toLong(rs.getObject("rule_id")),
            toInteger(rs.getObject("rule_version")),
            rs.getString("input_snapshot_json")),
        sampleId)
        .stream()
        .findFirst();
  }

  /** 只读查询，不加锁；仅用于回显 gold 标签与派生未保存时的 expectedFieldPaths。 */
  public Optional<GoldLabelReadRecord> readSample(long sampleId) {
    return jdbcTemplate.query(
        """
        SELECT
          id,
          dataset_role,
          CAST(input_snapshot_json AS CHAR) AS input_snapshot_json,
          CAST(field_changes_json AS CHAR) AS field_changes_json,
          CAST(gold_labels_json AS CHAR) AS gold_labels_json
        FROM ai_review_feedback_samples
        WHERE id = ?
        """,
        (rs, rowNum) -> new GoldLabelReadRecord(
            rs.getLong("id"),
            rs.getString("dataset_role"),
            rs.getString("input_snapshot_json"),
            rs.getString("field_changes_json"),
            rs.getString("gold_labels_json")),
        sampleId)
        .stream()
        .findFirst();
  }

  public int updateGoldLabels(long sampleId, String goldLabelsJson) {
    return jdbcTemplate.update(
        """
        UPDATE ai_review_feedback_samples
        SET gold_labels_json = CAST(? AS JSON)
        WHERE id = ? AND dataset_role = 'gold'
        """,
        goldLabelsJson,
        sampleId);
  }

  private Long toLong(Object value) {
    return value == null ? null : ((Number) value).longValue();
  }

  private Integer toInteger(Object value) {
    return value == null ? null : ((Number) value).intValue();
  }

  public record GoldSampleRecord(
      long id,
      String datasetRole,
      Long ruleId,
      Integer ruleVersion,
      String inputSnapshotJson) {}

  public record GoldLabelReadRecord(
      long id,
      String datasetRole,
      String inputSnapshotJson,
      String fieldChangesJson,
      String goldLabelsJson) {}
}
