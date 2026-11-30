package com.labelhub.backend.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.labelhub.backend.ai.AiReviewQualityRepository;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/**
 * 验证看板在「部分题目」任务场景下优先使用 task_items / t.quota 计算总题数与临近截止剩余条数，
 * 而不是错误地使用数据集 items 表的全量题目数。
 */
@ExtendWith(MockitoExtension.class)
class DashboardRepositoryTaskTotalTest {

  private static final String EXPECTED_TOTAL_EXPR =
      "COALESCE(NULLIF(task_item_counts.total_items, 0), NULLIF(t.quota, 0), item_counts.total_items, assignment_counts.total_assignments, 0)";

  @Mock
  private JdbcTemplate jdbcTemplate;

  @Mock
  private AiReviewQualityRepository qualityRepository;

  private DashboardRepository repository;

  @BeforeEach
  void setUp() {
    repository = new DashboardRepository(jdbcTemplate, qualityRepository);
  }

  @Test
  @SuppressWarnings("unchecked")
  void listDeadlineAlertsUsesSelectedTaskQuotaBeforeDatasetItemCount() throws Exception {
    when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(1L), eq(4)))
        .thenAnswer(invocation -> {
          RowMapper<DashboardRepository.DeadlineAlertRecord> mapper = invocation.getArgument(1);
          ResultSet rs = mock(ResultSet.class);
          when(rs.getLong("task_id")).thenReturn(101L);
          when(rs.getString("title")).thenReturn("部分题目任务");
          when(rs.getTimestamp("deadline")).thenReturn(Timestamp.valueOf(LocalDateTime.of(2026, 12, 1, 12, 0)));
          // 任务实际配额为 3（数据集 30 题），已通过 2 题，应剩余 1 题
          when(rs.getLong("total")).thenReturn(3L);
          when(rs.getLong("approved")).thenReturn(2L);
          when(rs.getLong("returned")).thenReturn(0L);
          when(rs.getLong("hours_left")).thenReturn(18L);
          return List.of(mapper.mapRow(rs, 0));
        });

    List<DashboardRepository.DeadlineAlertRecord> alerts = repository.listDeadlineAlerts(1L, 4);

    assertThat(alerts).hasSize(1);
    assertThat(alerts.get(0).pending()).isEqualTo(1L);
    assertThat(alerts.get(0).hoursLeft()).isEqualTo(18L);

    ArgumentCaptor<String> sqlCaptor = ArgumentCaptor.forClass(String.class);
    verify(jdbcTemplate).query(sqlCaptor.capture(), any(RowMapper.class), eq(1L), eq(4));
    String sql = sqlCaptor.getValue();
    assertThat(sql).contains("FROM task_items");
    assertThat(sql).contains(EXPECTED_TOTAL_EXPR);
    assertThat(sql).doesNotContain("COALESCE(item_counts.total_items, t.quota");
  }

  @Test
  @SuppressWarnings("unchecked")
  void listTaskProgressAndMilestonesUseSelectedTaskQuotaBeforeDatasetItemCount() {
    when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(1L), eq(12))).thenReturn(List.of());
    when(jdbcTemplate.query(anyString(), any(RowMapper.class), eq(1L), eq(4))).thenReturn(List.of());

    repository.listTaskProgress(1L, 12);
    repository.listTaskMilestones(1L, 4);

    ArgumentCaptor<String> progressSql = ArgumentCaptor.forClass(String.class);
    verify(jdbcTemplate).query(progressSql.capture(), any(RowMapper.class), eq(1L), eq(12));
    assertThat(progressSql.getValue()).contains("FROM task_items");
    assertThat(progressSql.getValue()).contains(EXPECTED_TOTAL_EXPR);

    ArgumentCaptor<String> milestoneSql = ArgumentCaptor.forClass(String.class);
    verify(jdbcTemplate).query(milestoneSql.capture(), any(RowMapper.class), eq(1L), eq(4));
    assertThat(milestoneSql.getValue()).contains("FROM task_items");
    assertThat(milestoneSql.getValue()).contains(EXPECTED_TOTAL_EXPR);
  }
}
