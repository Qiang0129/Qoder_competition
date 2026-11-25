package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 采集 SQL 契约：幂等 ON DUPLICATE KEY 不改不可变正文；时间关联条件；条件更新守卫。 */
class AiReviewFeedbackRepositoryTest {

  private static final LocalDateTime REVIEWED_AT = LocalDateTime.of(2026, 11, 20, 10, 0);

  @Test
  void insertSampleIsIdempotentOnHumanReviewIdOnly() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    new AiReviewFeedbackRepository(jdbc).insertSample(
        77L, 22L, 8L, 5L, 9L, 11L, 7L, 3, "approve", "理由",
        "[\"AGREEMENT\"]", "{\"city\":\"北京\"}", null, null,
        "{\"input\":{}}", "{\"decision\":\"PASS\"}", "execution_snapshot");

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    verify(jdbc).update(sql.capture(), args.capture());
    // ON DUPLICATE KEY 仅幂等：唯一可更新的列是幂等键自身，不触碰任何监督正文列。
    assertThat(sql.getValue()).contains(
        "ON DUPLICATE KEY UPDATE",
        "human_review_id = VALUES (human_review_id)");
    assertThat(sql.getValue()).doesNotContain("dataset_role = VALUES");
    assertThat(sql.getValue()).doesNotContain("INSERT IGNORE");
    assertThat(args.getValue()).hasSize(17).endsWith("execution_snapshot");
    assertThat(sql.getValue().chars().filter(c -> c == '?').count()).isEqualTo(args.getValue().length);
  }

  @Test
  @SuppressWarnings("unchecked")
  void findAiResultOnlyMatchesResultsCreatedBeforeHumanReview() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.query(anyString(), any(RowMapper.class), eq(22L), eq(Timestamp.valueOf(REVIEWED_AT))))
        .thenReturn(List.of());

    new AiReviewFeedbackRepository(jdbc).findAiResultForHumanReview(22L, REVIEWED_AT);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(22L), eq(Timestamp.valueOf(REVIEWED_AT)));
    assertThat(sql.getValue()).contains(
        "aj.status = 'succeeded'",
        "aj.result_created_at <= ?",
        "ORDER BY aj.result_created_at DESC");
  }

  @Test
  void updateRoleGuardsGoldFromDrainingBack() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);

    new AiReviewFeedbackRepository(jdbc).updateRole(55L, "training");
    new AiReviewFeedbackRepository(jdbc).updateRole(55L, "excluded");
    new AiReviewFeedbackRepository(jdbc).updateRole(55L, "gold");

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    verify(jdbc, org.mockito.Mockito.times(3)).update(sql.capture(), args.capture());
    // training/excluded 目标与 gold 转换都在 dataset_role <> 'gold' 守卫下执行。
    assertThat(sql.getAllValues().get(0)).contains("WHERE id = ? AND dataset_role <> 'gold'");
    assertThat(args.getAllValues().get(0)).containsExactly("training", 55L);
    assertThat(args.getAllValues().get(1)).containsExactly("excluded", 55L);
    // 转 gold 的语句同样不允许从 gold 状态重复写。
    assertThat(sql.getAllValues().get(2)).contains("WHERE id = ? AND dataset_role <> 'gold'");
    assertThat(args.getAllValues().get(2)).containsExactly(55L);
  }

  @Test
  void lockRoleSelectsSingleRowForUpdate() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.query(anyString(), any(org.springframework.jdbc.core.RowMapper.class), eq(55L)))
        .thenReturn(List.of("training"));

    new AiReviewFeedbackRepository(jdbc).lockRole(55L);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(org.springframework.jdbc.core.RowMapper.class), eq(55L));
    assertThat(sql.getValue()).isEqualTo(
        "SELECT dataset_role FROM ai_review_feedback_samples WHERE id = ? FOR UPDATE");
  }

  @Test
  void listSamplesExtractsAiDecisionFromFrozenSnapshot() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.query(anyString(), any(RowMapper.class), any(Object[].class))).thenReturn(List.of());

    new AiReviewFeedbackRepository(jdbc).listSamples(null, null, null, 20, 0L);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), any(Object[].class));
    // 列表只读冻结快照列，不关联后期可变的 ai_review_jobs。
    assertThat(sql.getValue()).contains(
        "JSON_UNQUOTE(JSON_EXTRACT(s.ai_result_snapshot_json, '$.decision')) AS ai_decision",
        "CAST(JSON_EXTRACT(s.ai_result_snapshot_json, '$.totalScore') AS DECIMAL(10,4)) AS ai_total_score");
    assertThat(sql.getValue()).doesNotContain("JOIN ai_review_jobs");
  }
}
