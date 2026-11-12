package com.labelhub.backend.ai;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 判断 × 人工最终裁决的唯一口径实现。
 *
 * <p>Repository 只产出计数立方体，所有「什么算一致」的判定集中在 {@code Accumulator.add}，
 * 因此 AI 仪表盘矩阵与 reviewer / owner review / owner dashboard 三处指标必然自洽，不会再漂移。
 *
 * <p>严格口径：只有 PASS×approve 与 REJECT×return 算一致。revise（人工动手改了才通过）
 * 与 escalate（争议升级）都不算一致，NEED_HUMAN_REVIEW（AI 弃权）计入分母但永远不计入分子。
 */
public final class AiQualityMetrics {

  /** 矩阵行顺序。 */
  public static final List<String> AI_DECISIONS = List.of("PASS", "NEED_HUMAN_REVIEW", "REJECT");

  /** 矩阵列顺序。人工裁决在写入边界已由 normalizeReviewDecision 归一为这 4 个值。 */
  public static final List<String> HUMAN_DECISIONS = List.of("approve", "revise", "return", "escalate");

  private AiQualityMetrics() {}

  /** 全部计数与比率都出自评估窗口内的已复核样本。 */
  public record Summary(
      long reviewedSamples,
      long falseRejectCount,
      long missCount,
      long strictAgreeCount,
      long rejectSamples,
      long passSamples,
      long needHumanCount,
      double falseRejectRate,
      double missRate,
      double agreementRate) {}

  public record GroupSummary(String groupKey, String groupName, String ruleVersion, Summary summary) {}

  public static Summary summarize(List<AiReviewQualityRepository.QualityMatrixRecord> cells) {
    Accumulator accumulator = new Accumulator();
    for (AiReviewQualityRepository.QualityMatrixRecord cell : cells) {
      accumulator.add(cell.aiDecision(), cell.humanDecision(), cell.count());
    }
    return accumulator.toSummary();
  }

  public static Map<Long, Summary> summarizeByReviewer(
      List<AiReviewQualityRepository.ReviewerQualityMatrixRecord> cells) {
    Map<Long, Accumulator> grouped = new LinkedHashMap<>();
    for (AiReviewQualityRepository.ReviewerQualityMatrixRecord cell : cells) {
      grouped.computeIfAbsent(cell.reviewerId(), key -> new Accumulator())
          .add(cell.aiDecision(), cell.humanDecision(), cell.count());
    }
    Map<Long, Summary> summaries = new LinkedHashMap<>();
    grouped.forEach((reviewerId, accumulator) -> summaries.put(reviewerId, accumulator.toSummary()));
    return summaries;
  }

  /** 保持 Repository 返回的首次出现顺序，排序与截断由调用方决定。 */
  public static List<GroupSummary> summarizeByGroup(
      List<AiReviewQualityRepository.GroupQualityMatrixRecord> cells) {
    Map<String, GroupBucket> grouped = new LinkedHashMap<>();
    for (AiReviewQualityRepository.GroupQualityMatrixRecord cell : cells) {
      GroupBucket bucket = grouped.computeIfAbsent(
          cell.groupKey(),
          key -> new GroupBucket(cell.groupName(), cell.ruleVersion(), new Accumulator()));
      bucket.accumulator().add(cell.aiDecision(), cell.humanDecision(), cell.count());
    }
    List<GroupSummary> summaries = new ArrayList<>(grouped.size());
    grouped.forEach((groupKey, bucket) -> summaries.add(new GroupSummary(
        groupKey, bucket.groupName(), bucket.ruleVersion(), bucket.accumulator().toSummary())));
    return summaries;
  }

  private static double ratio(long value, long total) {
    return total <= 0 ? 0D : (double) value / (double) total;
  }

  private record GroupBucket(String groupName, String ruleVersion, Accumulator accumulator) {}

  private static final class Accumulator {

    private long reviewedSamples;
    private long falseRejectCount;
    private long missCount;
    private long strictAgreeCount;
    private long rejectSamples;
    private long passSamples;
    private long needHumanCount;

    private void add(String aiDecision, String humanDecision, long count) {
      reviewedSamples += count;
      // SQL 已把 aiDecision 限定在三个值内，人工裁决也只有 4 个值，因此不需要兜底分支。
      switch (aiDecision) {
        case "PASS" -> {
          passSamples += count;
          if ("approve".equals(humanDecision)) {
            strictAgreeCount += count;
          } else if ("return".equals(humanDecision)) {
            missCount += count;
          }
        }
        case "REJECT" -> {
          rejectSamples += count;
          if ("return".equals(humanDecision)) {
            strictAgreeCount += count;
          } else if ("approve".equals(humanDecision)) {
            falseRejectCount += count;
          }
        }
        case "NEED_HUMAN_REVIEW" -> needHumanCount += count;
      }
    }

    private Summary toSummary() {
      return new Summary(
          reviewedSamples,
          falseRejectCount,
          missCount,
          strictAgreeCount,
          rejectSamples,
          passSamples,
          needHumanCount,
          ratio(falseRejectCount, rejectSamples),
          ratio(missCount, passSamples),
          ratio(strictAgreeCount, reviewedSamples));
    }
  }
}