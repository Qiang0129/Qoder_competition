package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class AiReviewGoldEvaluationMetricsTest {

  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void fieldMetricsCanonicalizeAndDedupePaths() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 2, "success", "PASS", "{\"accuracy\":90}",
            "[{\"fieldName\":\"title\"},{\"fieldPath\":\"/desc\"}]", 100, 50, null),
        item(2, 11, 2, "success", "REJECT", "{\"accuracy\":40}",
            "[{\"fieldName\":\"other\"}]", 120, 60, null));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[
           {"sampleId":"s1","annotationId":"10","expectedDecision":"PASS",
            "expectedFieldPaths":["title","/title","desc"]},
           {"sampleId":"s2","annotationId":"11","expectedDecision":"REJECT",
            "expectedFieldPaths":["/a/b"]}
         ]}
        """);

    ObjectNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode candidate = gold.path("candidate");

    assertThat(candidate.path("fieldLabeledSamples").asLong()).isEqualTo(2);
    assertThat(candidate.path("fieldTruePositive").asLong()).isEqualTo(2);
    assertThat(candidate.path("fieldFalsePositive").asLong()).isEqualTo(1);
    assertThat(candidate.path("fieldFalseNegative").asLong()).isEqualTo(1);
    assertThat(candidate.path("fieldIssuePrecision").asDouble()).isEqualTo(0.6667);
    assertThat(candidate.path("fieldIssueRecall").asDouble()).isEqualTo(0.6667);
  }

  @Test
  void canonicalExpectedDecisionCountsAndRatesAreNonNull() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 2, "success", "PASS", null, null, 100, 50, null),
        item(2, 11, 2, "success", "REJECT", null, null, 100, 50, null));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[
           {"sampleId":"s1","annotationId":"10","expectedDecision":"PASS"},
           {"sampleId":"s2","annotationId":"11","expectedDecision":"REJECT"}
         ]}
        """);

    ObjectNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode candidate = gold.path("candidate");

    assertThat(gold.path("approveCount").asLong()).isEqualTo(1);
    assertThat(gold.path("rejectCount").asLong()).isEqualTo(1);
    assertThat(candidate.path("falseRejectRate").isNull()).isFalse();
    assertThat(candidate.path("falsePassRate").isNull()).isFalse();
    assertThat(candidate.path("falseRejectRate").asDouble()).isEqualTo(0.0);
    assertThat(candidate.path("falsePassRate").asDouble()).isEqualTo(0.0);
  }

  @Test
  void fieldPathPointerDecodesThenEncodesWithoutDoubleEscaping() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 2, "success", "PASS", null,
            "[{\"fieldName\":\"a/b\"},{\"fieldName\":\"a~b\"}]", 100, 50, null));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[
           {"sampleId":"s1","annotationId":"10","expectedDecision":"PASS",
            "expectedFieldPaths":["/a~1b","/a~0b"]}
         ]}
        """);

    ObjectNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode candidate = gold.path("candidate");

    assertThat(candidate.path("fieldLabeledSamples").asLong()).isEqualTo(1);
    assertThat(candidate.path("fieldTruePositive").asLong()).isEqualTo(2);
    assertThat(candidate.path("fieldFalsePositive").asLong()).isZero();
    assertThat(candidate.path("fieldFalseNegative").asLong()).isZero();
  }

  @Test
  void illegalPointerIsSkippedInsteadOfSilentlyMadeValid() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 2, "success", "PASS", null,
            "[{\"fieldName\":\"a~2b\"}]", 100, 50, null));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[
           {"sampleId":"s1","annotationId":"10","expectedDecision":"PASS",
            "expectedFieldPaths":["/a~2b"]}
         ]}
        """);

    ObjectNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode candidate = gold.path("candidate");

    assertThat(candidate.path("fieldLabeledSamples").asLong()).isEqualTo(1);
    assertThat(candidate.path("fieldTruePositive").asLong()).isZero();
    assertThat(candidate.path("fieldFalsePositive").asLong()).isEqualTo(1);
    assertThat(candidate.path("fieldFalseNegative").asLong()).isZero();
  }

  @Test
  void scoreMaeMicroAveragesMatchedFiniteDimensions() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 2, "success", "PASS", "{\"accuracy\":80,\"completeness\":90,\"clarity\":50}",
            null, null, null, null),
        item(2, 11, 2, "success", "REJECT", "{\"accuracy\":75}",
            null, null, null, null));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[
           {"sampleId":"s1","annotationId":"10","expectedDecision":"PASS",
            "expectedScores":{"accuracy":90,"completeness":80,"missing":70,"bad":150}},
           {"sampleId":"s2","annotationId":"11","expectedDecision":"REJECT",
            "expectedScores":{"accuracy":70,"completeness":60}}
         ]}
        """);

    ObjectNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode candidate = gold.path("candidate");

    assertThat(candidate.path("comparedDimensions").asLong()).isEqualTo(3);
    assertThat(candidate.path("scoreMAE").asDouble()).isEqualTo(8.3333);
  }

  @Test
  void confidenceOneFallsIntoLastBucket() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 2, "success", "PASS", null, null, null, null,
            "{\"verification\":{\"confidence\":1.0}}"));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[{"sampleId":"s1","annotationId":"10","expectedDecision":"PASS"}]}
        """);

    ObjectNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode candidate = gold.path("candidate");
    JsonNode buckets = candidate.path("confidenceBuckets");

    assertThat(candidate.path("confidenceSamples").asLong()).isEqualTo(1);
    assertThat(buckets.isArray()).isTrue();
    assertThat(buckets.size()).isEqualTo(10);
    assertThat(buckets.path(9).path("count").asLong()).isEqualTo(1);
    assertThat(buckets.path(9).path("avgConfidence").asDouble()).isEqualTo(1.0);
    assertThat(buckets.path(9).path("accuracy").asDouble()).isEqualTo(1.0);
    assertThat(buckets.path(0).path("count").asLong()).isZero();
    assertThat(buckets.path(0).path("avgConfidence").isNull()).isTrue();
    assertThat(buckets.path(0).path("accuracy").isNull()).isTrue();
    assertThat(candidate.path("confidenceECE").asDouble()).isEqualTo(0.0);
  }

  @Test
  void emptySamplesProduceNullRates() throws Exception {
    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[]}
        """);

    JsonNode gold = AiReviewGoldEvaluationMetrics.build(mapper, List.of(), context);
    JsonNode candidate = gold.path("candidate");

    assertThat(gold.path("sampleCount").asInt()).isZero();
    assertThat(candidate.path("completionRate").isNull()).isTrue();
    assertThat(candidate.path("falseRejectRate").isNull()).isTrue();
    assertThat(candidate.path("falsePassRate").isNull()).isTrue();
    assertThat(candidate.path("strictAgreementRate").isNull()).isTrue();
    assertThat(candidate.path("coverage").isNull()).isTrue();
    assertThat(candidate.path("needHumanRate").isNull()).isTrue();
    assertThat(candidate.path("avgTotalTokens").isNull()).isTrue();
    assertThat(candidate.path("avgLatencyMs").isNull()).isTrue();
    assertThat(candidate.path("fieldIssuePrecision").isNull()).isTrue();
    assertThat(candidate.path("fieldIssueRecall").isNull()).isTrue();
    assertThat(candidate.path("scoreMAE").isNull()).isTrue();
    assertThat(candidate.path("confidenceECE").isNull()).isTrue();
  }

  @Test
  void missingClassDenominatorProducesNullRate() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 2, "success", "PASS", null, null, 100, 50, null));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[{"sampleId":"s1","annotationId":"10","expectedDecision":"PASS"}]}
        """);

    ObjectNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode candidate = gold.path("candidate");

    assertThat(candidate.path("falseRejectRate").asDouble()).isEqualTo(0.0);
    assertThat(candidate.path("falsePassRate").isNull()).isTrue();
  }

  @Test
  void failedItemsCountIntoSampleDenominator() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 2, "success", "PASS", null, null, 100, 50, null),
        item(2, 11, 2, "failed", null, null, null, null, null, null),
        item(3, 12, 2, "success", "REJECT", null, null, 100, 50, null));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":false,"baselineVersion":1,"candidateVersion":2,
         "samples":[
           {"sampleId":"s1","annotationId":"10","expectedDecision":"PASS"},
           {"sampleId":"s2","annotationId":"11","expectedDecision":"PASS"},
           {"sampleId":"s3","annotationId":"12","expectedDecision":"REJECT"}
         ]}
        """);

    ObjectNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode candidate = gold.path("candidate");

    assertThat(candidate.path("successCount").asLong()).isEqualTo(2);
    assertThat(candidate.path("completionRate").asDouble()).isEqualTo(0.6667);
    assertThat(candidate.path("coverage").asDouble()).isEqualTo(0.6667);
    assertThat(candidate.path("strictAgreementRate").asDouble()).isEqualTo(0.6667);
    assertThat(candidate.path("falseRejectRate").asDouble()).isEqualTo(0.0);
    assertThat(candidate.path("falsePassRate").asDouble()).isEqualTo(0.0);
    assertThat(candidate.path("needHumanRate").asDouble()).isEqualTo(0.0);
  }

  @Test
  void bootstrapUsesSameVersionForBothSides() throws Exception {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 5, "success", "PASS", null, null, 100, 40, null),
        item(2, 11, 5, "success", "REJECT", null, null, 120, 50, null));

    JsonNode context = mapper.readTree("""
        {"datasetVersion":"gold-eval-v1","bootstrap":true,"baselineVersion":5,"candidateVersion":5,
         "samples":[
           {"sampleId":"s1","annotationId":"10","expectedDecision":"PASS"},
           {"sampleId":"s2","annotationId":"11","expectedDecision":"REJECT"}
         ]}
        """);

    JsonNode gold = AiReviewGoldEvaluationMetrics.build(mapper, items, context);
    JsonNode baseline = gold.path("baseline");
    JsonNode candidate = gold.path("candidate");

    assertThat(gold.path("bootstrap").asBoolean()).isTrue();
    assertThat(baseline.path("successCount").asLong()).isEqualTo(2);
    assertThat(candidate.path("successCount").asLong()).isEqualTo(2);
    assertThat(baseline.path("coverage").asDouble()).isEqualTo(1.0);
    assertThat(candidate.path("coverage").asDouble()).isEqualTo(1.0);
    assertThat(baseline.path("falseRejectRate").asDouble()).isEqualTo(0.0);
    assertThat(candidate.path("falseRejectRate").asDouble()).isEqualTo(0.0);
    assertThat(baseline.path("avgTotalTokens").asDouble()).isEqualTo(110.0);
    assertThat(candidate.path("avgTotalTokens").asDouble()).isEqualTo(110.0);
  }

  private static AiReviewEvalRepository.EvalItemRecord item(
      long id,
      long annotationId,
      int version,
      String status,
      String decision,
      String scoresJson,
      String fieldIssuesJson,
      Integer tokens,
      Integer latencyMs,
      String executionSnapshotJson) {
    return new AiReviewEvalRepository.EvalItemRecord(
        id,
        annotationId,
        version,
        status,
        decision,
        null,
        scoresJson,
        null,
        null,
        null,
        fieldIssuesJson,
        tokens == null ? null : tokens / 2,
        tokens == null ? null : tokens / 2,
        tokens,
        latencyMs,
        null,
        executionSnapshotJson);
  }
}
