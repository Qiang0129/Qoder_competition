package com.labelhub.backend.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.labelhub.backend.ai.AiReviewQualityRepository;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class ReviewRepositoryQueueTest {

  @Test
  void pendingAnnotationsUsePendingFilterAndAiPriorityOrder() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ReviewRepository repository = new ReviewRepository(jdbc, mock(AiReviewQualityRepository.class));
    when(jdbc.query(any(String.class), any(RowMapper.class), eq(2L), eq(20), eq(0)))
        .thenReturn(List.of());

    repository.listAnnotations(4L, 2L, null, true, 20, 0);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(2L), eq(20), eq(0));
    assertThat(sql.getValue())
        .contains("an.status = 'reviewing'")
        .contains("NOT EXISTS")
        .contains("WHEN aj.decision = 'REJECT' THEN 0")
        .contains("WHEN aj.decision IS NULL THEN 2")
        .contains("an.updated_at DESC");
  }

  @Test
  void nonPendingAnnotationsKeepOriginalOrder() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ReviewRepository repository = new ReviewRepository(jdbc, mock(AiReviewQualityRepository.class));
    when(jdbc.query(any(String.class), any(RowMapper.class), eq(2L), eq(20), eq(0)))
        .thenReturn(List.of());

    repository.listAnnotations(4L, 2L, null, false, 20, 0);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(2L), eq(20), eq(0));
    assertThat(sql.getValue())
        .doesNotContain("WHEN aj.decision = 'REJECT' THEN 0")
        .doesNotContain("pending_hr");
  }

  @Test
  void activeBatchesIncludePartiallyReviewedTasks() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ReviewRepository repository = new ReviewRepository(jdbc, mock(AiReviewQualityRepository.class));
    when(jdbc.query(any(String.class), any(RowMapper.class), eq(10), eq(0)))
        .thenReturn(List.of());

    repository.listBatches(4L, "active", null, 10, 0);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(10), eq(0));
    assertThat(sql.getValue())
        .contains("HAVING pending > 0")
        .doesNotContain("HAVING pending > 0 AND reviewed = 0");
  }

  @Test
  void batchesUseLatestJobToAvoidFanOut() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ReviewRepository repository = new ReviewRepository(jdbc, mock(AiReviewQualityRepository.class));
    when(jdbc.query(any(String.class), any(RowMapper.class), eq(10), eq(0)))
        .thenReturn(List.of());

    repository.listBatches(4L, null, null, 10, 0);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(10), eq(0));
    assertThat(sql.getValue())
        .contains("SELECT latest_job.id")
        .contains("ORDER BY latest_job.finished_at DESC, latest_job.id DESC")
        .doesNotContain("ai_review_jobs aj ON aj.annotation_id = an.id");
  }
}
