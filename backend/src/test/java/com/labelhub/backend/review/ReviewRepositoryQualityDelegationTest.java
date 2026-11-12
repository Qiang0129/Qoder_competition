package com.labelhub.backend.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * reviewer 侧一致率与抽检覆盖率改为委托后的等价性契约。
 *
 * <p>守住两点：作用域仍然只按 reviewerId / 条目级分派过滤，返回值严格等于口径函数的输出。
 */
@ExtendWith(MockitoExtension.class)
class ReviewRepositoryQualityDelegationTest {

  private static final long REVIEWER_ID = 4L;
  private static final LocalDateTime START = LocalDateTime.of(2026, 10, 13, 0, 0);
  private static final LocalDateTime END = LocalDateTime.of(2026, 11, 12, 0, 0);

  @Mock
  private JdbcTemplate jdbcTemplate;

  @Mock
  private AiReviewQualityRepository qualityRepository;

  private ReviewRepository repository;

  @BeforeEach
  void setUp() {
    repository = new ReviewRepository(jdbcTemplate, qualityRepository);
  }

  /** 16. 一致率委托：reviewerId 正确、无额外作用域谓词、返回 strictAgree/reviewedSamples。 */
  @Test
  void consistencyDelegatesToSharedMetricsWithReviewerScopeOnly() {
    List<AiReviewQualityRepository.QualityMatrixRecord> cells = List.of(
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "approve", 4),
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "revise", 2),
        new AiReviewQualityRepository.QualityMatrixRecord("REJECT", "return", 1),
        new AiReviewQualityRepository.QualityMatrixRecord("NEED_HUMAN_REVIEW", "approve", 3));
    when(qualityRepository.getQualityMatrix(any())).thenReturn(cells);

    ReviewRepository.ReviewerAiConsistencyCounts counts =
        repository.countReviewerAiConsistency(REVIEWER_ID, START, END);

    AiQualityMetrics.Summary expected = AiQualityMetrics.summarize(cells);
    assertThat(counts.consistent()).isEqualTo(expected.strictAgreeCount());
    assertThat(counts.total()).isEqualTo(expected.reviewedSamples());
    // revise 不算一致、弃权进分母：5/10 而不是旧口径的宽判定。
    assertThat(counts.consistent()).isEqualTo(5);
    assertThat(counts.total()).isEqualTo(10);

    ArgumentCaptor<QualityFilter> captor = ArgumentCaptor.forClass(QualityFilter.class);
    verify(qualityRepository).getQualityMatrix(captor.capture());
    QualityFilter filter = captor.getValue();
    assertThat(filter.reviewerId()).isEqualTo(REVIEWER_ID);
    assertThat(filter.ownerId()).isNull();
    assertThat(filter.startAt()).isEqualTo(START);
    assertThat(filter.endExclusive()).isEqualTo(END);
    assertThat(filter.scopePredicate()).isEmpty();
    assertThat(filter.scopePredicateHr2()).isEmpty();
    verifyNoInteractions(jdbcTemplate);
  }

  /** 17. 抽检覆盖率委托：作用域是条目级分派过滤器，返回 passReviewed/passTotal。 */
  @Test
  void samplingCoverageDelegatesWithItemAssignmentScope() {
    when(qualityRepository.getDecisionWindowCounts(any()))
        .thenReturn(new AiReviewQualityRepository.DecisionWindowCountsRecord(12, 2, 6, 5));

    ReviewRepository.ReviewerSamplingCoverageCounts counts =
        repository.countReviewerSamplingCoverage(REVIEWER_ID, START, END);

    assertThat(counts.sampled()).isEqualTo(5);
    assertThat(counts.total()).isEqualTo(6);

    ArgumentCaptor<QualityFilter> captor = ArgumentCaptor.forClass(QualityFilter.class);
    verify(qualityRepository).getDecisionWindowCounts(captor.capture());
    QualityFilter filter = captor.getValue();
    assertThat(filter.reviewerId()).isEqualTo(REVIEWER_ID);
    assertThat(filter.startAt()).isEqualTo(START);
    assertThat(filter.endExclusive()).isEqualTo(END);
    // 文本块内联拼接会吃掉 "=" 后的空格，用正则匹配绑定值，不绑死排版细节。
    assertThat(filter.scopePredicate().replaceAll("\\s+", " "))
        .startsWith(" AND ")
        .contains("ti_any.reviewer_id IS NOT NULL")
        .containsPattern("ti\\.reviewer_id\\s*=\\s*" + REVIEWER_ID)
        .contains("a.task_id")
        .contains("a.item_id")
        // 出结论窗口外层没有 hr 行，谓词引用 hr 会直接 SQL 报错。
        .doesNotContain("hr.");
    assertThat(filter.scopePredicateHr2()).isEmpty();
    verifyNoInteractions(jdbcTemplate);
  }

  /** 17b. 没有 PASS 样本时覆盖率为 0，不抛异常也不产生 NaN。 */
  @Test
  void samplingCoverageHandlesEmptyWindow() {
    when(qualityRepository.getDecisionWindowCounts(any()))
        .thenReturn(new AiReviewQualityRepository.DecisionWindowCountsRecord(0, 0, 0, 0));

    ReviewRepository.ReviewerSamplingCoverageCounts counts =
        repository.countReviewerSamplingCoverage(REVIEWER_ID, START, END);

    assertThat(counts.sampled()).isZero();
    assertThat(counts.total()).isZero();
  }
}
