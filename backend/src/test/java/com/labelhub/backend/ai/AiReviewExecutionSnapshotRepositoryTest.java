package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class AiReviewExecutionSnapshotRepositoryTest {

  private static final String SNAPSHOT = "{\"schemaVersion\":1}";

  @Test
  void productionUpdateBindsSnapshotAndJobIdInTheSameStatement() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    new AiReviewRepository(jdbc).createResult(11L, "{}", 85.0, "PASS", "ok", "[]", "[]", "[]",
        "rule", "{}", "model", 10, 1, 2, 3, SNAPSHOT);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    verify(jdbc).update(sql.capture(), args.capture());
    assertThat(sql.getValue()).contains("execution_snapshot_json = CAST(? AS JSON)", "WHERE id = ?");
    assertThat(args.getValue()).hasSize(16).endsWith(SNAPSHOT, 11L);
    assertThat(sql.getValue().chars().filter(c -> c == '?').count()).isEqualTo(args.getValue().length);
  }

  @Test
  void evaluationUpdateBindsSnapshotTogetherWithItemResult() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    new AiReviewEvalRepository(jdbc).markItemSuccess(2L, "PASS", 85.0, "{}", "ok", "[]", "[]", "[]",
        1, 2, 3, 10, SNAPSHOT);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    verify(jdbc).update(sql.capture(), args.capture());
    assertThat(sql.getValue()).contains("execution_snapshot_json = CAST(? AS JSON)", "WHERE id = ?");
    assertThat(args.getValue()).hasSize(13).endsWith(SNAPSHOT, 2L);
    assertThat(sql.getValue().chars().filter(c -> c == '?').count()).isEqualTo(args.getValue().length);
  }

  @Test
  @SuppressWarnings("unchecked")
  void productionQueryMapsSnapshotIncludingLegacyNull() throws Exception {
    for (String value : new String[]{null, SNAPSHOT}) {
      JdbcTemplate jdbc = mock(JdbcTemplate.class);
      ResultSet rs = mock(ResultSet.class);
      when(rs.getString("execution_snapshot_json")).thenReturn(value);
      when(jdbc.query(anyString(), any(RowMapper.class), eq(22L))).thenAnswer(invocation -> {
        RowMapper<AiReviewRepository.AiReviewResultRecord> mapper = invocation.getArgument(1);
        return List.of(mapper.mapRow(rs, 0));
      });
      assertThat(new AiReviewRepository(jdbc).findResultByAnnotation(22L).orElseThrow().executionSnapshotJson())
          .isEqualTo(value);
    }
  }

  @Test
  @SuppressWarnings("unchecked")
  void evaluationQueryMapsSnapshotIncludingLegacyNull() throws Exception {
    for (String value : new String[]{null, SNAPSHOT}) {
      JdbcTemplate jdbc = mock(JdbcTemplate.class);
      ResultSet rs = mock(ResultSet.class);
      when(rs.getString("execution_snapshot_json")).thenReturn(value);
      when(jdbc.query(anyString(), any(RowMapper.class), eq(99L))).thenAnswer(invocation -> {
        RowMapper<AiReviewEvalRepository.EvalItemRecord> mapper = invocation.getArgument(1);
        return List.of(mapper.mapRow(rs, 0));
      });
      assertThat(new AiReviewEvalRepository(jdbc).listItems(99L).getFirst().executionSnapshotJson()).isEqualTo(value);
      assertThat(new AiReviewEvalRepository(jdbc).listPendingItems(99L).getFirst().executionSnapshotJson()).isEqualTo(value);
    }
  }
}
