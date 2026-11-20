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

class AiReviewModelRoutingRepositoryTest {

  @Test
  void updateIncrementsRevisionAndRequiresExpectedRevision() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.update(anyString(), any(), any(), any(), any(), any())).thenReturn(1);

    new AiReviewModelRoutingRepository(jdbc).update(7L, true, false, 3, 1L);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).update(sql.capture(), eq(7L), eq(true), eq(false), eq(1L), eq(3));
    assertThat(sql.getValue())
        .contains("revision = revision + 1")
        .contains("WHERE id = 1 AND revision = ?");
  }

  @Test
  @SuppressWarnings("unchecked")
  void findForUpdateLocksTheSingleRow() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.query(anyString(), any(RowMapper.class))).thenReturn(List.of());

    new AiReviewModelRoutingRepository(jdbc).findForUpdate();

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class));
    assertThat(sql.getValue())
        .contains("FOR UPDATE")
        .contains("WHERE id = 1");
  }

  @Test
  @SuppressWarnings("unchecked")
  void findMapsNullableRoutingFields() throws Exception {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    ResultSet rs = mock(ResultSet.class);
    when(rs.getLong("id")).thenReturn(1L);
    when(rs.getObject("fallback_config_id")).thenReturn(null);
    when(rs.getBoolean("fallback_on_failure")).thenReturn(false);
    when(rs.getBoolean("verify_with_fallback")).thenReturn(false);
    when(rs.getInt("revision")).thenReturn(1);
    when(rs.getObject("updated_by")).thenReturn(null);
    when(rs.getTimestamp("updated_at")).thenReturn(null);
    when(jdbc.query(anyString(), any(RowMapper.class))).thenAnswer(invocation -> {
      RowMapper<AiReviewModelRoutingRepository.RoutingRecord> mapper = invocation.getArgument(1);
      return List.of(mapper.mapRow(rs, 0));
    });

    AiReviewModelRoutingRepository.RoutingRecord record =
        new AiReviewModelRoutingRepository(jdbc).find().orElseThrow();

    assertThat(record.fallbackConfigId()).isNull();
    assertThat(record.fallbackOnFailure()).isFalse();
    assertThat(record.verifyWithFallback()).isFalse();
    assertThat(record.revision()).isEqualTo(1);
    assertThat(record.updatedBy()).isNull();
    assertThat(record.updatedAt()).isNull();
  }
}
