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

class AiReviewCalibrationRepositoryTest {

  @Test
  void goldSampleSqlSelectsLatestPerItemAndIsParameterized() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewCalibrationRepository repository = new AiReviewCalibrationRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), eq(2041L), eq(7L), eq(3), eq(500)))
        .thenReturn(List.of());

    repository.findGoldSamples(2041L, 7L, 3);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(2041L), eq(7L), eq(3), eq(500));
    assertThat(sql.getValue())
        .contains("FROM ai_review_feedback_samples")
        .contains("dataset_role = 'gold'")
        .contains("MAX(latest.id)")
        .contains("latest.item_id = s.item_id")
        .contains("ORDER BY s.id ASC")
        .contains("LIMIT ?");
  }
}
