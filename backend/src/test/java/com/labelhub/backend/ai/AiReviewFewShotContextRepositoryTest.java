package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

/** 第6项仓库契约：老 Agent 领取 SQL 必须屏蔽已冻结上下文的任务，冻结更新同语句绑定 JSON 与 id。 */
class AiReviewFewShotContextRepositoryTest {

  private static final String CONTEXT = "{\"retrievalVersion\":\"lexical-few-shot-v1\",\"examples\":[]}";

  @Test
  void legacyFindNextPendingJobBlocksFrozenContext() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.query(anyString(), anyRowMapper(), ArgumentMatchers.any(Object[].class)))
        .thenReturn(List.of());
    AiReviewRepository repository = new AiReviewRepository(jdbc);

    repository.findNextPendingJob();

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), anyRowMapper(), ArgumentMatchers.any(Object[].class));
    assertThat(sql.getValue()).contains("aj.context_snapshot_json IS NULL");
    assertThat(sql.getValue()).contains("FOR UPDATE SKIP LOCKED");
  }

  @Test
  void contextAwareFindNextPendingJobAllowsFrozenContext() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.query(anyString(), anyRowMapper(), ArgumentMatchers.any(Object[].class)))
        .thenReturn(List.of());
    AiReviewRepository repository = new AiReviewRepository(jdbc);

    repository.findNextPendingJobWithContext();

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), anyRowMapper(), ArgumentMatchers.any(Object[].class));
    assertThat(sql.getValue()).doesNotContain("aj.context_snapshot_json IS NULL");
    assertThat(sql.getValue()).contains("FOR UPDATE SKIP LOCKED");
  }

  @Test
  void freezeBindsContextAndJobIdInOneStatement() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    new AiReviewRepository(jdbc).freezeJobContextSnapshot(11L, CONTEXT);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
    verify(jdbc).update(sql.capture(), args.capture());
    assertThat(sql.getValue()).contains("context_snapshot_json = CAST(? AS JSON)", "WHERE id = ?");
    assertThat(args.getValue()).containsExactly(CONTEXT, 11L);
    assertThat(sql.getValue().chars().filter(c -> c == '?').count()).isEqualTo(args.getValue().length);
  }

  @SuppressWarnings("unchecked")
  private static <T> RowMapper<T> anyRowMapper() {
    return ArgumentMatchers.any(RowMapper.class);
  }
}
