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

class AiReviewRepositoryPublishedRuleTest {

  private static final long RULE_ID = 7L;
  private static final long TASK_ID = 2041L;

  @Test
  void enabledRuleReadsPublishedVersionHistoryNotDraft() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), eq(RULE_ID))).thenReturn(List.of());

    repository.findEnabledRule(RULE_ID);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(RULE_ID));
    assertThat(sql.getValue())
        .contains("JOIN ai_review_rule_versions v ON v.rule_id = r.id AND v.version = r.published_version")
        .contains("v.name")
        .contains("v.scope_task_id")
        .contains("r.status = 'enabled'");
  }

  @Test
  void defaultRuleMatchesTaskScopeFromPublishedVersion() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.query(anyString(), any(RowMapper.class), eq(TASK_ID))).thenReturn(List.of());

    repository.findDefaultEnabledRule(TASK_ID);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).query(sql.capture(), any(RowMapper.class), eq(TASK_ID));
    assertThat(sql.getValue())
        .contains("v.scope_task_id = ?")
        .contains("CASE WHEN v.scope_task_id IS NULL THEN 1 ELSE 0 END")
        .doesNotContain("r.scope_task_id = ?");
  }

  @Test
  void publishRuleMovesPointerWithoutTouchingDraftContent() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    AiReviewRepository repository = new AiReviewRepository(jdbc);
    when(jdbc.update(anyString(), eq(2), eq(RULE_ID))).thenReturn(1);

    repository.publishRule(RULE_ID, 2);

    ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
    verify(jdbc).update(sql.capture(), eq(2), eq(RULE_ID));
    assertThat(sql.getValue())
        .contains("SET published_version = ?")
        .contains("status = 'enabled'")
        .doesNotContain("version = version + 1");
  }
}
