package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * 金标发布门禁纯计算：只收集拒绝原因，不校验 run/manifest/environment/version，
 * 那些规则归属与冻结一致性校验由另一批次负责。
 *
 * <p>关键指标缺失一律拒绝而不按 0 处理；字段召回、维度误差、置信度校准属于条件指标，
 * 没有可用分母时不拒绝（由响应 UI 以 null 显示为不适用）。
 */
public final class AiReviewReleaseGate {

  private static final long MIN_SAMPLE_COUNT = 20;
  private static final long MIN_CLASS_COUNT = 5;
  private static final double MAX_FALSE_REJECT_RATE = 0.05;
  private static final double MAX_FALSE_PASS_RATE = 0.10;
  private static final double MIN_COVERAGE = 0.5;
  private static final double MIN_FIELD_RECALL = 0.8;
  private static final double MAX_SCORE_MAE = 10.0;
  private static final double MAX_CONFIDENCE_ECE = 0.2;

  private AiReviewReleaseGate() {}

  /** 返回稳定中文拒绝原因列表；空列表表示通过本批次的固定门槛。 */
  public static List<String> rejectReasons(JsonNode goldSummary, boolean hasPublishedBaseline) {
    List<String> reasons = new ArrayList<>();
    if (goldSummary == null || !goldSummary.isObject()) {
      reasons.add("缺少金标评估汇总，无法执行发布门禁");
      return reasons;
    }

    JsonNode sampleCountNode = goldSummary.path("sampleCount");
    boolean sampleCountKnown = sampleCountNode.isIntegralNumber();
    long sampleCount = sampleCountKnown ? sampleCountNode.asLong() : -1;
    if (!sampleCountKnown) {
      reasons.add("缺少金标样本数（sampleCount），无法验证样本规模门槛");
    } else if (sampleCount < MIN_SAMPLE_COUNT) {
      reasons.add("金标样本数不足：需 >=20，实际 " + sampleCount);
    }

    checkClassCount(goldSummary, "approveCount", "通过类样本不足：approve 需 >=5，实际 ",
        "缺少通过类样本数（approveCount），无法验证两类样本门槛", reasons);
    checkClassCount(goldSummary, "rejectCount", "打回类样本不足：return/revise 需 >=5，实际 ",
        "缺少打回类样本数（rejectCount），无法验证两类样本门槛", reasons);

    JsonNode candidate = goldSummary.path("candidate");
    if (!candidate.isObject()) {
      reasons.add("缺少候选版本指标，无法验证发布门槛");
    } else {
      checkCandidate(candidate, sampleCountKnown, sampleCount, reasons);
      checkOptionalMetrics(candidate, reasons);
      if (hasPublishedBaseline) {
        checkBaselineComparison(
            goldSummary.path("baseline"), candidate, sampleCountKnown, sampleCount, reasons);
      }
    }
    return reasons;
  }

  private static void checkClassCount(
      JsonNode gold,
      String field,
      String belowMessage,
      String missingMessage,
      List<String> reasons) {
    JsonNode value = gold.path(field);
    if (!value.isIntegralNumber()) {
      reasons.add(missingMessage);
    } else if (value.asLong() < MIN_CLASS_COUNT) {
      reasons.add(belowMessage + value.asLong());
    }
  }

  private static void checkCandidate(
      JsonNode candidate,
      boolean sampleCountKnown,
      long sampleCount,
      List<String> reasons) {
    JsonNode successCount = candidate.path("successCount");
    if (!successCount.isIntegralNumber()) {
      reasons.add("缺少候选成功样本数（successCount），无法验证完成门槛");
    } else if (sampleCountKnown && successCount.asLong() != sampleCount) {
      reasons.add("候选存在失败或缺失项：successCount " + successCount.asLong()
          + " != sampleCount " + sampleCount);
    }

    requireAtMost(candidate, "falseRejectRate", MAX_FALSE_REJECT_RATE,
        "候选误杀率（falseRejectRate）缺失或分母为空，无法验证发布门槛",
        "候选误杀率过高：falseRejectRate ", " > 0.05", reasons);
    requireAtMost(candidate, "falsePassRate", MAX_FALSE_PASS_RATE,
        "候选漏放率（falsePassRate）缺失或分母为空，无法验证发布门槛",
        "候选漏放率过高：falsePassRate ", " > 0.10", reasons);
    requireAtLeast(candidate, "coverage", MIN_COVERAGE,
        "候选有效覆盖率（coverage）缺失或分母为空，无法验证发布门槛",
        "候选有效覆盖率不足：coverage ", " < 0.5", reasons);
  }

  private static void checkBaselineComparison(
      JsonNode baseline,
      JsonNode candidate,
      boolean sampleCountKnown,
      long sampleCount,
      List<String> reasons) {
    if (!baseline.isObject()) {
      reasons.add("缺少基线版本指标，无法与已发布版本比较");
      return;
    }

    JsonNode baselineSuccess = baseline.path("successCount");
    if (!baselineSuccess.isIntegralNumber()) {
      reasons.add("缺少基线成功样本数（successCount），无法验证基线完成门槛");
    } else if (sampleCountKnown && baselineSuccess.asLong() != sampleCount) {
      reasons.add("基线存在失败或缺失项：successCount " + baselineSuccess.asLong()
          + " != sampleCount " + sampleCount);
    }

    if (!hasFiniteNumber(baseline, "falsePassRate")) {
      reasons.add("基线漏放率（falsePassRate）缺失或分母为空，无法与候选比较");
    } else if (!hasFiniteNumber(candidate, "falsePassRate")) {
      reasons.add("候选漏放率（falsePassRate）缺失或分母为空，无法与基线比较");
    } else if (candidate.get("falsePassRate").asDouble() > baseline.get("falsePassRate").asDouble()) {
      reasons.add("候选漏放率高于基线："
          + candidate.get("falsePassRate").asText() + " > "
          + baseline.get("falsePassRate").asText());
    }

    if (!hasFiniteNumber(baseline, "strictAgreementRate")) {
      reasons.add("基线严格一致率（strictAgreementRate）缺失或分母为空，无法与候选比较");
    } else if (!hasFiniteNumber(candidate, "strictAgreementRate")) {
      reasons.add("候选严格一致率（strictAgreementRate）缺失或分母为空，无法与基线比较");
    } else if (candidate.get("strictAgreementRate").asDouble()
        < baseline.get("strictAgreementRate").asDouble()) {
      reasons.add("候选严格一致率低于基线："
          + candidate.get("strictAgreementRate").asText() + " < "
          + baseline.get("strictAgreementRate").asText());
    }
  }

  private static void checkOptionalMetrics(JsonNode candidate, List<String> reasons) {
    long fieldRecallDenominator =
        integral(candidate, "fieldTruePositive") + integral(candidate, "fieldFalseNegative");
    if (fieldRecallDenominator > 0) {
      if (!hasFiniteNumber(candidate, "fieldIssueRecall")) {
        reasons.add("候选字段召回率（fieldIssueRecall）缺失或非有限，无法验证发布门槛");
      } else if (candidate.get("fieldIssueRecall").asDouble() < MIN_FIELD_RECALL) {
        reasons.add("候选字段召回率不足：fieldIssueRecall "
            + candidate.get("fieldIssueRecall").asText() + " < 0.8");
      }
    }

    long comparedDimensions = integral(candidate, "comparedDimensions");
    if (comparedDimensions > 0) {
      if (!hasFiniteNumber(candidate, "scoreMAE")) {
        reasons.add("候选维度分数误差（scoreMAE）缺失或非有限，无法验证发布门槛");
      } else if (candidate.get("scoreMAE").asDouble() > MAX_SCORE_MAE) {
        reasons.add("候选维度分数误差过大：scoreMAE "
            + candidate.get("scoreMAE").asText() + " > 10");
      }
    }

    long confidenceSamples = integral(candidate, "confidenceSamples");
    if (confidenceSamples > 0) {
      if (!hasFiniteNumber(candidate, "confidenceECE")) {
        reasons.add("候选置信度校准误差（confidenceECE）缺失或非有限，无法验证发布门槛");
      } else if (candidate.get("confidenceECE").asDouble() > MAX_CONFIDENCE_ECE) {
        reasons.add("候选置信度校准误差过大：confidenceECE "
            + candidate.get("confidenceECE").asText() + " > 0.2");
      }
    }
  }

  private static void requireAtMost(
      JsonNode candidate,
      String field,
      double threshold,
      String missingMessage,
      String prefix,
      String suffix,
      List<String> reasons) {
    if (!hasFiniteNumber(candidate, field)) {
      reasons.add(missingMessage);
      return;
    }
    double value = candidate.get(field).asDouble();
    if (value < 0 || value > 1) {
      reasons.add("候选指标非法：" + field + " " + candidate.get(field).asText()
          + " 超出 [0,1] 范围");
      return;
    }
    if (value > threshold) {
      reasons.add(prefix + candidate.get(field).asText() + suffix);
    }
  }

  private static void requireAtLeast(
      JsonNode candidate,
      String field,
      double threshold,
      String missingMessage,
      String prefix,
      String suffix,
      List<String> reasons) {
    if (!hasFiniteNumber(candidate, field)) {
      reasons.add(missingMessage);
      return;
    }
    double value = candidate.get(field).asDouble();
    if (value < 0 || value > 1) {
      reasons.add("候选指标非法：" + field + " " + candidate.get(field).asText()
          + " 超出 [0,1] 范围");
      return;
    }
    if (value < threshold) {
      reasons.add(prefix + candidate.get(field).asText() + suffix);
    }
  }

  private static long integral(JsonNode node, String field) {
    if (node == null) {
      return 0;
    }
    JsonNode value = node.path(field);
    return value.isIntegralNumber() ? value.asLong() : 0;
  }

  private static boolean hasFiniteNumber(JsonNode node, String field) {
    if (node == null || !node.has(field)) {
      return false;
    }
    JsonNode value = node.get(field);
    return value != null && value.isNumber() && Double.isFinite(value.asDouble());
  }
}
