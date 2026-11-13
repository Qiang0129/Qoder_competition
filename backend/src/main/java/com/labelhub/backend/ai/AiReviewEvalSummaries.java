package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A/B 汇总的唯一口径：只使用成功结果；人工参考仅 approve/return 进入准确率分母。 */
final class AiReviewEvalSummaries {

  private AiReviewEvalSummaries() {}

  static ObjectNode build(
      ObjectMapper objectMapper,
      List<AiReviewEvalRepository.EvalItemRecord> items,
      Map<Long, String> humanDecisions,
      int baselineVersion,
      int candidateVersion) {
    VersionStats baseline = new VersionStats();
    VersionStats candidate = new VersionStats();
    Map<Long, AiReviewEvalRepository.EvalItemRecord> baselineItems = new HashMap<>();
    Map<Long, AiReviewEvalRepository.EvalItemRecord> candidateItems = new HashMap<>();
    Set<Long> annotations = new LinkedHashSet<>();
    long decisionChanged = 0;
    double scoreDeltaSum = 0;
    long scoreDeltaCount = 0;
    long humanReviewed = 0;

    for (AiReviewEvalRepository.EvalItemRecord item : items) {
      annotations.add(item.annotationId());
      if (item.ruleVersion() == baselineVersion) {
        baseline.add(item);
        baselineItems.put(item.annotationId(), item);
      } else if (item.ruleVersion() == candidateVersion) {
        candidate.add(item);
        candidateItems.put(item.annotationId(), item);
      }
    }

    for (Long annotationId : annotations) {
      AiReviewEvalRepository.EvalItemRecord base = baselineItems.get(annotationId);
      AiReviewEvalRepository.EvalItemRecord cand = candidateItems.get(annotationId);
      if (isSuccess(base) && isSuccess(cand)
          && base.decision() != null && cand.decision() != null) {
        if (!base.decision().equals(cand.decision())) {
          decisionChanged += 1;
        }
        if (base.totalScore() != null && cand.totalScore() != null) {
          scoreDeltaSum += cand.totalScore() - base.totalScore();
          scoreDeltaCount += 1;
        }
      }
      String humanDecision = humanDecisions.get(annotationId);
      if (isHumanReference(humanDecision)) {
        humanReviewed += 1;
        baseline.addHuman(base, humanDecision);
        candidate.addHuman(cand, humanDecision);
      }
    }

    ObjectNode root = objectMapper.createObjectNode();
    root.put("sampleCount", annotations.size());
    root.put("humanReviewedCount", humanReviewed);
    root.put("decisionChangedCount", decisionChanged);
    root.put("scoreComparedCount", scoreDeltaCount);
    root.put("avgScoreDelta", scoreDeltaCount == 0 ? 0D : round4(scoreDeltaSum / scoreDeltaCount));
    root.put("baselineTokens", baseline.totalTokens);
    root.put("candidateTokens", candidate.totalTokens);
    root.set("baseline", baseline.toJson(objectMapper));
    root.set("candidate", candidate.toJson(objectMapper));
    // 正值表示候选版本更好：误杀/漏检减少、严格一致率提升。
    root.put("falseReturnDelta", baseline.falseReturn - candidate.falseReturn);
    root.put("missDelta", baseline.miss - candidate.miss);
    root.put("agreementRateDelta", candidate.agreementRate() - baseline.agreementRate());
    return root;
  }

  private static boolean isSuccess(AiReviewEvalRepository.EvalItemRecord item) {
    return item != null && "success".equals(item.status());
  }

  private static boolean isHumanReference(String decision) {
    return "approve".equals(decision) || "return".equals(decision);
  }

  private static double ratio(long value, long total) {
    return total <= 0 ? 0D : (double) value / (double) total;
  }

  private static double round4(double value) {
    return Math.round(value * 10000D) / 10000D;
  }

  private static final class VersionStats {

    private long successCount;
    private long passSamples;
    private long rejectSamples;
    private long needHumanSamples;
    private long falseReturn;
    private long miss;
    private long strictAgree;
    private long reviewedCount;
    private long totalTokens;

    private void add(AiReviewEvalRepository.EvalItemRecord item) {
      if (!isSuccess(item)) {
        return;
      }
      successCount += 1;
      totalTokens += item.totalTokens() == null ? 0 : item.totalTokens();
      if (item.decision() == null) {
        return;
      }
      switch (item.decision()) {
        case "PASS" -> passSamples += 1;
        case "REJECT" -> rejectSamples += 1;
        case "NEED_HUMAN_REVIEW" -> needHumanSamples += 1;
        default -> {
          // 模型返回未知 decision 时只计入成功数，不进入质量分母。
        }
      }
    }

    private void addHuman(AiReviewEvalRepository.EvalItemRecord item, String humanDecision) {
      if (!isSuccess(item) || item.decision() == null) {
        return;
      }
      reviewedCount += 1;
      switch (item.decision()) {
        case "PASS" -> {
          if ("approve".equals(humanDecision)) {
            strictAgree += 1;
          } else if ("return".equals(humanDecision)) {
            miss += 1;
          }
        }
        case "REJECT" -> {
          if ("return".equals(humanDecision)) {
            strictAgree += 1;
          } else if ("approve".equals(humanDecision)) {
            falseReturn += 1;
          }
        }
        default -> {
          // NEED_HUMAN_REVIEW 计入分母，不计入分子。
        }
      }
    }

    private double agreementRate() {
      return ratio(strictAgree, reviewedCount);
    }

    private ObjectNode toJson(ObjectMapper objectMapper) {
      ObjectNode node = objectMapper.createObjectNode();
      node.put("successCount", successCount);
      node.put("reviewedCount", reviewedCount);
      node.put("passSamples", passSamples);
      node.put("rejectSamples", rejectSamples);
      node.put("needHumanSamples", needHumanSamples);
      node.put("falseReturnCount", falseReturn);
      node.put("missCount", miss);
      node.put("strictAgreeCount", strictAgree);
      node.put("falseReturnRate", ratio(falseReturn, rejectSamples));
      node.put("missRate", ratio(miss, passSamples));
      node.put("agreementRate", agreementRate());
      node.put("totalTokens", totalTokens);
      return node;
    }
  }
}
