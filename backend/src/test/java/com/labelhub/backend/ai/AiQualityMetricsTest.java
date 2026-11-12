package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelhub.backend.ai.AiReviewQualityRepository.GroupQualityMatrixRecord;
import com.labelhub.backend.ai.AiReviewQualityRepository.QualityMatrixRecord;
import com.labelhub.backend.ai.AiReviewQualityRepository.ReviewerQualityMatrixRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 口径函数的契约测试。
 *
 * <p>方案 B 把「什么算一致」全部收敛到这里，因此这组测试是防止口径再次漂移的唯一防线：
 * 逐格断言 12 种组合，而不是只测几个汇总数字。
 */
class AiQualityMetricsTest {

  /** 1. 12 格全排列：只有 PASS∧approve 与 REJECT∧return 计一致，逐格断言。 */
  @Test
  void onlyPassApproveAndRejectReturnCountAsAgreement() {
    for (String aiDecision : AiQualityMetrics.AI_DECISIONS) {
      for (String humanDecision : AiQualityMetrics.HUMAN_DECISIONS) {
        AiQualityMetrics.Summary summary =
            AiQualityMetrics.summarize(List.of(new QualityMatrixRecord(aiDecision, humanDecision, 1)));

        boolean shouldAgree = ("PASS".equals(aiDecision) && "approve".equals(humanDecision))
            || ("REJECT".equals(aiDecision) && "return".equals(humanDecision));
        assertThat(summary.strictAgreeCount())
            .as("%s × %s 的一致数", aiDecision, humanDecision)
            .isEqualTo(shouldAgree ? 1 : 0);
        assertThat(summary.reviewedSamples())
            .as("%s × %s 必须进分母", aiDecision, humanDecision)
            .isEqualTo(1);
        assertThat(summary.agreementRate()).isEqualTo(shouldAgree ? 1D : 0D);
      }
    }
  }

  /** 1b. 12 格各 1 条时汇总自洽：一致 2、误杀 1、漏检 1、弃权 4。 */
  @Test
  void fullMatrixAggregatesToSelfConsistentTotals() {
    AiQualityMetrics.Summary summary = AiQualityMetrics.summarize(fullMatrix(1));

    assertThat(summary.reviewedSamples()).isEqualTo(12);
    assertThat(summary.strictAgreeCount()).isEqualTo(2);
    assertThat(summary.falseRejectCount()).isEqualTo(1);
    assertThat(summary.missCount()).isEqualTo(1);
    assertThat(summary.needHumanCount()).isEqualTo(4);
    assertThat(summary.passSamples()).isEqualTo(4);
    assertThat(summary.rejectSamples()).isEqualTo(4);
    assertThat(summary.agreementRate()).isEqualTo(2D / 12D);
    assertThat(summary.falseRejectRate()).isEqualTo(1D / 4D);
    assertThat(summary.missRate()).isEqualTo(1D / 4D);
  }

  /** 2. revise 既不算误杀也不算漏检，但进分母。 */
  @Test
  void reviseIsNeitherFalseRejectNorMissButStillCountsAsSample() {
    AiQualityMetrics.Summary summary = AiQualityMetrics.summarize(List.of(
        new QualityMatrixRecord("REJECT", "revise", 3),
        new QualityMatrixRecord("PASS", "revise", 5)));

    assertThat(summary.reviewedSamples()).isEqualTo(8);
    assertThat(summary.falseRejectCount()).isZero();
    assertThat(summary.missCount()).isZero();
    assertThat(summary.strictAgreeCount()).isZero();
    assertThat(summary.rejectSamples()).isEqualTo(3);
    assertThat(summary.passSamples()).isEqualTo(5);
    assertThat(summary.falseRejectRate()).isZero();
    assertThat(summary.missRate()).isZero();
  }

  /** 2b. escalate 同样不算误杀，避免把争议升级当成 AI 判错。 */
  @Test
  void escalateIsNotCountedAsFalseReject() {
    AiQualityMetrics.Summary summary =
        AiQualityMetrics.summarize(List.of(new QualityMatrixRecord("REJECT", "escalate", 4)));

    assertThat(summary.reviewedSamples()).isEqualTo(4);
    assertThat(summary.falseRejectCount()).isZero();
    assertThat(summary.strictAgreeCount()).isZero();
    assertThat(summary.rejectSamples()).isEqualTo(4);
  }

  /** 3. 弃权四格全部进分母与 needHumanCount，不进任何分子。 */
  @Test
  void needHumanReviewCountsInDenominatorOnly() {
    List<QualityMatrixRecord> cells = AiQualityMetrics.HUMAN_DECISIONS.stream()
        .map(human -> new QualityMatrixRecord("NEED_HUMAN_REVIEW", human, 2))
        .toList();

    AiQualityMetrics.Summary summary = AiQualityMetrics.summarize(cells);

    assertThat(summary.reviewedSamples()).isEqualTo(8);
    assertThat(summary.needHumanCount()).isEqualTo(8);
    assertThat(summary.strictAgreeCount()).isZero();
    assertThat(summary.falseRejectCount()).isZero();
    assertThat(summary.missCount()).isZero();
    assertThat(summary.passSamples()).isZero();
    assertThat(summary.rejectSamples()).isZero();
    assertThat(summary.agreementRate()).isZero();
    // 分母为 0 时比率必须是 0 而不是 NaN。
    assertThat(summary.falseRejectRate()).isZero();
    assertThat(summary.missRate()).isZero();
  }

  /** 4. 空列表不抛异常、不产生 NaN。 */
  @Test
  void emptyCellsProduceZeroesWithoutNaN() {
    AiQualityMetrics.Summary summary = AiQualityMetrics.summarize(List.of());

    assertThat(summary.reviewedSamples()).isZero();
    assertThat(summary.strictAgreeCount()).isZero();
    assertThat(summary.falseRejectCount()).isZero();
    assertThat(summary.missCount()).isZero();
    assertThat(summary.needHumanCount()).isZero();
    assertThat(summary.agreementRate()).isZero();
    assertThat(summary.falseRejectRate()).isZero();
    assertThat(summary.missRate()).isZero();
    assertThat(Double.isNaN(summary.agreementRate())).isFalse();
    assertThat(Double.isNaN(summary.falseRejectRate())).isFalse();
    assertThat(Double.isNaN(summary.missRate())).isFalse();
    assertThat(AiQualityMetrics.summarizeByReviewer(List.of())).isEmpty();
    assertThat(AiQualityMetrics.summarizeByGroup(List.of())).isEmpty();
  }

  /** 5. 三个入口共用 accumulate，对同一批数据必须给出相同比率。 */
  @Test
  void allThreeEntryPointsShareTheSameAccumulation() {
    List<QualityMatrixRecord> cells = List.of(
        new QualityMatrixRecord("PASS", "approve", 4),
        new QualityMatrixRecord("PASS", "return", 1),
        new QualityMatrixRecord("REJECT", "approve", 1),
        new QualityMatrixRecord("REJECT", "return", 1),
        new QualityMatrixRecord("NEED_HUMAN_REVIEW", "approve", 1));

    AiQualityMetrics.Summary flat = AiQualityMetrics.summarize(cells);
    AiQualityMetrics.Summary byReviewer = AiQualityMetrics.summarizeByReviewer(
        cells.stream().map(c -> new ReviewerQualityMatrixRecord(4L, c.aiDecision(), c.humanDecision(), c.count())).toList()
    ).get(4L);
    AiQualityMetrics.Summary byGroup = AiQualityMetrics.summarizeByGroup(
        cells.stream().map(c -> new GroupQualityMatrixRecord(
            "1", "规则一", "1", c.aiDecision(), c.humanDecision(), c.count())).toList()
    ).get(0).summary();

    assertThat(byReviewer).isEqualTo(flat);
    assertThat(byGroup).isEqualTo(flat);
  }

  /** 6. 无截断时各分组样本量之和等于全量，且保持首次出现顺序。 */
  @Test
  void groupSampleCountsSumToOverallTotal() {
    List<GroupQualityMatrixRecord> cells = new ArrayList<>();
    cells.add(new GroupQualityMatrixRecord("2", "规则二", "3", "PASS", "approve", 1));
    cells.addAll(fullMatrix(1).stream()
        .map(c -> new GroupQualityMatrixRecord("1", "规则一", "1", c.aiDecision(), c.humanDecision(), c.count()))
        .toList());

    List<AiQualityMetrics.GroupSummary> groups = AiQualityMetrics.summarizeByGroup(cells);
    long total = AiQualityMetrics.summarize(fullMatrix(1)).reviewedSamples() + 1;

    assertThat(groups).extracting(AiQualityMetrics.GroupSummary::groupKey).containsExactly("2", "1");
    assertThat(groups.stream().mapToLong(g -> g.summary().reviewedSamples()).sum()).isEqualTo(total);
    assertThat(groups.get(0).ruleVersion()).isEqualTo("3");
    assertThat(groups.get(0).summary().agreementRate()).isEqualTo(1D);
  }

  /** 6b. 按审核员分组时样本归属最终裁决人，不重复计入历史轮次。 */
  @Test
  void reviewerGroupingKeepsSamplesSeparated() {
    Map<Long, AiQualityMetrics.Summary> summaries = AiQualityMetrics.summarizeByReviewer(List.of(
        new ReviewerQualityMatrixRecord(4L, "PASS", "return", 2),
        new ReviewerQualityMatrixRecord(5L, "PASS", "approve", 3)));

    assertThat(summaries).containsOnlyKeys(4L, 5L);
    assertThat(summaries.get(4L).reviewedSamples()).isEqualTo(2);
    assertThat(summaries.get(4L).agreementRate()).isZero();
    assertThat(summaries.get(5L).reviewedSamples()).isEqualTo(3);
    assertThat(summaries.get(5L).agreementRate()).isEqualTo(1D);
  }

  /** 3 × 4 = 12 格，每格 count 条，用于汇总自洽性断言。 */
  private static List<QualityMatrixRecord> fullMatrix(long count) {
    List<QualityMatrixRecord> cells = new ArrayList<>();
    for (String aiDecision : AiQualityMetrics.AI_DECISIONS) {
      for (String humanDecision : AiQualityMetrics.HUMAN_DECISIONS) {
        cells.add(new QualityMatrixRecord(aiDecision, humanDecision, count));
      }
    }
    return cells;
  }
}
