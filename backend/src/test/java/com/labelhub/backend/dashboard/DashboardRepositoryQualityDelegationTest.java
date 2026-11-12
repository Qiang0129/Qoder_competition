package com.labelhub.backend.dashboard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.labelhub.backend.ai.AiQualityMetrics;
import com.labelhub.backend.ai.AiReviewQualityRepository;
import com.labelhub.backend.ai.AiReviewQualityRepository.QualityFilter;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * owner 数据看板一致率改为委托后的等价性契约。
 *
 * <p>看板与 owner review 页必须给出同一个数字，否则同一份数据在两个页面互相矛盾。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class DashboardRepositoryQualityDelegationTest {

  private static final long OWNER_ID = 1L;
  private static final LocalDateTime START = LocalDateTime.of(2026, 10, 13, 0, 0);
  private static final LocalDateTime END = LocalDateTime.of(2026, 11, 12, 0, 0);

  @Mock
  private JdbcTemplate jdbcTemplate;

  @Mock
  private AiReviewQualityRepository qualityRepository;

  private DashboardRepository repository;

  @BeforeEach
  void setUp() {
    repository = new DashboardRepository(jdbcTemplate, qualityRepository);
    // 争议数 / 已复核数 / 提交数都走 queryLong，与一致率无关，统一置 0 隔离干扰。
    when(jdbcTemplate.queryForObject(anyString(), eq(Number.class), any(Object[].class))).thenReturn(0L);
  }

  /** 18. 看板一致率等于口径函数输出，且两份 owner 作用域谓词都传入。 */
  @Test
  void disputeStatsConsistencyDelegatesWithBothOwnerScopePredicates() {
    List<AiReviewQualityRepository.QualityMatrixRecord> cells = List.of(
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "approve", 5),
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "return", 1),
        new AiReviewQualityRepository.QualityMatrixRecord("REJECT", "approve", 1),
        new AiReviewQualityRepository.QualityMatrixRecord("REJECT", "return", 2),
        new AiReviewQualityRepository.QualityMatrixRecord("NEED_HUMAN_REVIEW", "revise", 2));
    when(qualityRepository.getQualityMatrix(any())).thenReturn(cells);

    DashboardRepository.DisputeStatsRecord stats = repository.getDisputeStats(OWNER_ID, START, END);

    AiQualityMetrics.Summary expected = AiQualityMetrics.summarize(cells);
    assertThat(expected.strictAgreeCount()).isEqualTo(7);
    assertThat(expected.reviewedSamples()).isEqualTo(11);
    assertThat(stats.consistencyRate()).isEqualTo(7D / 11D);

    ArgumentCaptor<QualityFilter> captor = ArgumentCaptor.forClass(QualityFilter.class);
    verify(qualityRepository).getQualityMatrix(captor.capture());
    QualityFilter filter = captor.getValue();
    assertThat(filter.ownerId()).isEqualTo(OWNER_ID);
    assertThat(filter.reviewerId()).isNull();
    assertThat(filter.startAt()).isEqualTo(START);
    assertThat(filter.endExclusive()).isEqualTo(END);
    assertThat(filter.scopePredicate())
        .contains("task_user_allocations")
        .contains("hr.reviewer_id")
        .contains("task_items");
    assertThat(filter.scopePredicateHr2())
        .contains("task_user_allocations")
        .contains("hr2.reviewer_id")
        .contains("task_items");
    // 两份谓词只差别名，语义必须完全一致。
    assertThat(filter.scopePredicateHr2())
        .isEqualTo(filter.scopePredicate().replace("hr.reviewer_id", "hr2.reviewer_id"));
  }

  /** 18b. 没有样本时一致率为 0，不产生 NaN。 */
  @Test
  void disputeStatsConsistencyIsZeroWithoutSamples() {
    when(qualityRepository.getQualityMatrix(any())).thenReturn(List.of());

    DashboardRepository.DisputeStatsRecord stats = repository.getDisputeStats(OWNER_ID, START, END);

    assertThat(stats.consistencyRate()).isZero();
    assertThat(Double.isNaN(stats.consistencyRate())).isFalse();
  }
}
