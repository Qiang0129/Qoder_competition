package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class AiReviewReleaseGateTest {

  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void boundaryValuesPassWithoutPublishedBaseline() {
    ObjectNode gold = gold(20, 5, 15, 20, 0.05, 0.10, 0.5, 0.9, 0.8, 10.0, 0.2);

    assertThat(AiReviewReleaseGate.rejectReasons(gold, false)).isEmpty();
  }

  @Test
  void rejectsValuesBeyondThresholds() {
    ObjectNode gold = gold(20, 4, 4, 19, 0.06, 0.11, 0.49, 0.9, 0.79, 10.1, 0.21);
    ObjectNode candidate = (ObjectNode) gold.get("candidate");
    candidate.put("fieldTruePositive", 1);
    candidate.put("fieldFalseNegative", 1);
    candidate.put("comparedDimensions", 1);
    candidate.put("confidenceSamples", 1);

    List<String> reasons = AiReviewReleaseGate.rejectReasons(gold, false);

    assertThat(reasons)
        .anySatisfy(reason -> assertThat(reason).contains("approve"))
        .anySatisfy(reason -> assertThat(reason).contains("return/revise"))
        .anySatisfy(reason -> assertThat(reason).contains("successCount"))
        .anySatisfy(reason -> assertThat(reason).contains("误杀率过高"))
        .anySatisfy(reason -> assertThat(reason).contains("漏放率过高"))
        .anySatisfy(reason -> assertThat(reason).contains("覆盖率不足"))
        .anySatisfy(reason -> assertThat(reason).contains("字段召回率不足"))
        .anySatisfy(reason -> assertThat(reason).contains("维度分数误差过大"))
        .anySatisfy(reason -> assertThat(reason).contains("置信度校准误差过大"));
  }

  @Test
  void rejectsInsufficientSampleCount() {
    ObjectNode gold = gold(19, 10, 9, 19, 0.05, 0.10, 0.5, 0.9, null, null, null);

    assertThat(AiReviewReleaseGate.rejectReasons(gold, false))
        .anySatisfy(reason -> assertThat(reason).contains("样本数不足"));
  }

  @Test
  void missingKeyMetricRejects() {
    ObjectNode gold = gold(20, 10, 10, 20, 0.05, null, 0.5, 0.9, null, null, null);

    assertThat(AiReviewReleaseGate.rejectReasons(gold, false))
        .anySatisfy(reason ->
            assertThat(reason).contains("候选漏放率（falsePassRate）缺失或分母为空"));
  }

  @Test
  void optionalMetricsNullAreNotApplicable() {
    ObjectNode gold = gold(20, 10, 10, 20, 0.05, 0.10, 0.5, 0.9, null, null, null);

    assertThat(AiReviewReleaseGate.rejectReasons(gold, false)).isEmpty();
  }

  @Test
  void publishedBaselineComparisonPassesAtEquality() {
    ObjectNode gold = goldWithBaseline(20, 10, 10, 20, 0.05, 0.9, 20, 0.05, 0.05, 0.5, 0.9);

    assertThat(AiReviewReleaseGate.rejectReasons(gold, true)).isEmpty();
  }

  @Test
  void publishedBaselineRequiresFullCompletion() {
    ObjectNode gold = goldWithBaseline(20, 10, 10, 19, 0.05, 0.9, 20, 0.05, 0.05, 0.5, 0.9);

    assertThat(AiReviewReleaseGate.rejectReasons(gold, true))
        .anySatisfy(reason -> assertThat(reason).contains("基线存在失败"));
  }

  @Test
  void publishedBaselineRejectsWorseCandidate() {
    ObjectNode gold = goldWithBaseline(20, 10, 10, 20, 0.05, 0.9, 20, 0.05, 0.06, 0.5, 0.8);

    List<String> reasons = AiReviewReleaseGate.rejectReasons(gold, true);

    assertThat(reasons)
        .anySatisfy(reason -> assertThat(reason).contains("候选漏放率高于基线"))
        .anySatisfy(reason -> assertThat(reason).contains("候选严格一致率低于基线"));
    assertThat(reasons).noneMatch(reason -> reason.contains("基线存在失败"));
  }

  @Test
  void negativeRatesReject() {
    ObjectNode gold = gold(20, 10, 10, 20, -0.1, -0.1, -0.1, 0.9, null, null, null);

    assertThat(AiReviewReleaseGate.rejectReasons(gold, false))
        .anySatisfy(reason -> assertThat(reason).contains("falseRejectRate"))
        .anySatisfy(reason -> assertThat(reason).contains("falsePassRate"))
        .anySatisfy(reason -> assertThat(reason).contains("coverage"));
  }

  @Test
  void optionalMetricMissingWithApplicableDenominatorRejects() {
    ObjectNode gold = gold(20, 10, 10, 20, 0.05, 0.10, 0.5, 0.9, null, null, null);
    ObjectNode candidate = (ObjectNode) gold.get("candidate");
    candidate.put("fieldTruePositive", 1);
    candidate.put("fieldFalseNegative", 1);
    candidate.put("comparedDimensions", 1);
    candidate.put("confidenceSamples", 1);

    assertThat(AiReviewReleaseGate.rejectReasons(gold, false))
        .anySatisfy(reason -> assertThat(reason).contains("字段召回率"))
        .anySatisfy(reason -> assertThat(reason).contains("维度分数误差"))
        .anySatisfy(reason -> assertThat(reason).contains("置信度校准误差"));
  }

  @Test
  void missingGoldSummaryRejects() {
    assertThat(AiReviewReleaseGate.rejectReasons(null, false))
        .containsExactly("缺少金标评估汇总，无法执行发布门禁");
  }

  private ObjectNode gold(
      long sampleCount,
      long approve,
      long reject,
      long candidateSuccess,
      Double falseRejectRate,
      Double falsePassRate,
      Double coverage,
      Double strictAgreementRate,
      Double fieldRecall,
      Double scoreMae,
      Double confidenceEce) {
    ObjectNode gold = mapper.createObjectNode();
    gold.put("sampleCount", sampleCount);
    gold.put("approveCount", approve);
    gold.put("rejectCount", reject);
    gold.set("candidate", candidate(candidateSuccess, falseRejectRate, falsePassRate, coverage,
        strictAgreementRate, fieldRecall, scoreMae, confidenceEce));
    return gold;
  }

  private ObjectNode goldWithBaseline(
      long sampleCount,
      long approve,
      long reject,
      long baselineSuccess,
      Double baselineFalsePassRate,
      Double baselineStrictAgreementRate,
      long candidateSuccess,
      Double candidateFalseRejectRate,
      Double candidateFalsePassRate,
      Double candidateCoverage,
      Double candidateStrictAgreementRate) {
    ObjectNode gold = gold(sampleCount, approve, reject, candidateSuccess, candidateFalseRejectRate,
        candidateFalsePassRate, candidateCoverage, candidateStrictAgreementRate, null, null, null);
    ObjectNode baseline = mapper.createObjectNode();
    baseline.put("successCount", baselineSuccess);
    put(baseline, "falsePassRate", baselineFalsePassRate);
    put(baseline, "strictAgreementRate", baselineStrictAgreementRate);
    gold.set("baseline", baseline);
    return gold;
  }

  private ObjectNode candidate(
      long success,
      Double falseRejectRate,
      Double falsePassRate,
      Double coverage,
      Double strictAgreementRate,
      Double fieldRecall,
      Double scoreMae,
      Double confidenceEce) {
    ObjectNode node = mapper.createObjectNode();
    node.put("successCount", success);
    put(node, "falseRejectRate", falseRejectRate);
    put(node, "falsePassRate", falsePassRate);
    put(node, "coverage", coverage);
    put(node, "strictAgreementRate", strictAgreementRate);
    put(node, "fieldIssueRecall", fieldRecall);
    put(node, "scoreMAE", scoreMae);
    put(node, "confidenceECE", confidenceEce);
    return node;
  }

  private void put(ObjectNode node, String field, Double value) {
    if (value == null) {
      node.putNull(field);
    } else {
      node.put(field, value);
    }
  }
}
