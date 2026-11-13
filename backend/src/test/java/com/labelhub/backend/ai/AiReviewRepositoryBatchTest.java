package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class AiReviewRepositoryBatchTest {

  private static final long TASK_ID = 2041L;

  @Test
  void batchCandidateSqlUsesLatestRevisionAndLatestJob() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), eq(TASK_ID), eq(100)))
        .thenReturn(List.of());

    repository.listBatchCandidates(TASK_ID, 100);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(TASK_ID), eq(100));
    assertThat(sql.getValue())
        .contains("ORDER BY latest.revision_no DESC, latest.id DESC")
        .contains("ORDER BY j.id DESC")
        .contains("a.status <> 'voided'")
        .contains("(aj.id IS NULL OR aj.status = 'failed')")
        .contains("COUNT(*) OVER()")
        .contains("LIMIT ?");
  }

  @Test
  void dashboardKpiSqlAggregatesTokens() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.queryForObject(anyString(), any(RowMapper.class)))
        .thenReturn(new AiReviewRepository.DashboardKpiRecord(
            0, 0, 0, 0, 0, 0, 0, 0D, 0, 0, 0, 0));

    repository.getDashboardKpi();

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).queryForObject(sql.capture(), any(RowMapper.class));
    assertThat(sql.getValue())
        .contains("SUM(aj.input_tokens)")
        .contains("SUM(aj.output_tokens)")
        .contains("SUM(aj.total_tokens)")
        .contains("token_job_count");
  }

  @Test
  void previewSampleSqlFiltersVoidedAndDeleted() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), eq(123L))).thenReturn(List.of());

    repository.findPreviewSample(123L);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(123L));
    assertThat(sql.getValue())
        .contains("FROM annotations an")
        .contains("CAST(i.raw_payload AS CHAR)")
        .contains("an.status <> 'voided'")
        .contains("a.status <> 'voided'")
        .contains("t.deleted_at IS NULL");
  }

  @Test
  void taskContextSqlFiltersDeletedTask() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), eq(TASK_ID))).thenReturn(List.of());

    repository.findBatchTaskContext(TASK_ID);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(TASK_ID));
    assertThat(sql.getValue())
        .contains("FROM tasks")
        .contains("deleted_at IS NULL")
        .contains("aiReviewRuleId");
  }

  @Test
  void failedRetryResetsBudgetAndRequiresFailedStatus() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.update(anyString(), eq(99L))).thenReturn(1);

    repository.retryFailedJob(99L);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).update(sql.capture(), eq(99L));
    assertThat(sql.getValue())
        .contains("retry_count = 0")
        .contains("WHERE id = ? AND status = 'failed'");
  }

  @Test
  void conditionalStatusUpdateRequiresExpectedStatus() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.update(anyString(), eq("reviewing"), eq(1L), eq("ai_reviewing"))).thenReturn(1);

    repository.updateAnnotationStatusIfCurrent(1L, "ai_reviewing", "reviewing");

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).update(sql.capture(), eq("reviewing"), eq(1L), eq("ai_reviewing"));
    assertThat(sql.getValue())
        .contains("WHERE id = ? AND status = ?")
        .contains("status <> 'voided'");
  }
}
