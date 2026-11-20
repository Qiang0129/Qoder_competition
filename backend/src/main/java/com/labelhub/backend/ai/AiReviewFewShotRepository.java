package com.labelhub.backend.ai;

import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第6项独立检索核心的候选只读仓库：仅取本任务 training 样本，
 * 同任务同 item 存在 gold 样本时整组让位，目标 item 以参数占位符排除。
 *
 * <p>不拼接任何值进 SQL，只按占位符数量动态生成 NOT IN 列表。
 */
@Repository
public class AiReviewFewShotRepository {

  /** 只选检索打分必需的字段；JSON 列以后端约定 CAST AS CHAR 读取。 */
  public record TrainingCandidate(
      long id,
      long humanReviewId,
      long taskId,
      long itemId,
      Timestamp createdAt,
      String humanDecision,
      String reason,
      String errorTypesJson,
      String originalAnswerJson,
      String correctedAnswerJson,
      String fieldChangesJson,
      String inputSnapshotJson) {}

  private static final String SELECT_SQL = """
      SELECT
        f.id,
        f.human_review_id,
        f.task_id,
        f.item_id,
        f.created_at,
        f.human_decision,
        f.reason,
        CAST(f.error_types_json AS CHAR) AS error_types_json,
        CAST(f.original_answer_json AS CHAR) AS original_answer_json,
        CAST(f.corrected_answer_json AS CHAR) AS corrected_answer_json,
        CAST(f.field_changes_json AS CHAR) AS field_changes_json,
        CAST(f.input_snapshot_json AS CHAR) AS input_snapshot_json
      FROM ai_review_feedback_samples f
      WHERE f.task_id = ?
        AND f.dataset_role = 'training'
        AND NOT EXISTS (
          SELECT 1
          FROM ai_review_feedback_samples g
          WHERE g.task_id = f.task_id
            AND g.item_id = f.item_id
            AND g.dataset_role = 'gold'
        )
      """;

  private final JdbcTemplate jdbcTemplate;

  public AiReviewFewShotRepository(JdbcTemplate jdbcTemplate) {
    this.jdbcTemplate = jdbcTemplate;
  }

  public List<TrainingCandidate> listTrainingCandidates(long taskId, Set<Long> excludedItemIds) {
    StringBuilder sql = new StringBuilder(SELECT_SQL);
    List<Object> args = new ArrayList<>();
    args.add(taskId);
    Set<Long> excluded = excludedItemIds == null ? Set.of() : excludedItemIds;
    List<String> placeholders = new ArrayList<>();
    for (Long itemId : excluded) {
      if (itemId != null) {
        placeholders.add("?");
        args.add(itemId);
      }
    }
    if (!placeholders.isEmpty()) {
      sql.append("  AND f.item_id NOT IN (")
          .append(String.join(", ", placeholders))
          .append(")\n");
    }
    sql.append("ORDER BY f.created_at DESC, f.id DESC\nLIMIT 100");
    return jdbcTemplate.query(sql.toString(), (rs, rowNum) -> new TrainingCandidate(
        rs.getLong("id"),
        rs.getLong("human_review_id"),
        rs.getLong("task_id"),
        rs.getLong("item_id"),
        rs.getTimestamp("created_at"),
        rs.getString("human_decision"),
        rs.getString("reason"),
        rs.getString("error_types_json"),
        rs.getString("original_answer_json"),
        rs.getString("corrected_answer_json"),
        rs.getString("field_changes_json"),
        rs.getString("input_snapshot_json")), args.toArray());
  }
}
