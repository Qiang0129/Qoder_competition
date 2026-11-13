package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AiReviewEvalSummariesTest {

  private final ObjectMapper objectMapper = new ObjectMapper();

  @Test
  void summaryComparesDecisionsScoresAndHumanReference() {
    List<AiReviewEvalRepository.EvalItemRecord> items = List.of(
        item(1, 10, 1, "success", "PASS", 90.0, 100),
        item(2, 10, 2, "success", "REJECT", 60.0, 120),
        item(3, 11, 1, "success", "REJECT", 55.0, 100),
        item(4, 11, 2, "success", "REJECT", 58.0, 120),
        item(5, 12, 1, "failed", null, null, null),
        item(6, 12, 2, "success", "PASS", 85.0, 140));

    ObjectNode summary = AiReviewEvalSummaries.build(
        objectMapper,
        items,
        Map.of(10L, "approve", 11L, "return"),
        1,
        2);

    assertThat(summary.path("sampleCount").asInt()).isEqualTo(3);
    assertThat(summary.path("humanReviewedCount").asInt()).isEqualTo(2);
    assertThat(summary.path("decisionChangedCount").asInt()).isEqualTo(1);
    assertThat(summary.path("scoreComparedCount").asInt()).isEqualTo(2);
    assertThat(summary.path("avgScoreDelta").asDouble()).isEqualTo(-13.5);
    assertThat(summary.path("baselineTokens").asInt()).isEqualTo(200);
    assertThat(summary.path("candidateTokens").asInt()).isEqualTo(380);
    assertThat(summary.path("baseline").path("falseReturnCount").asInt()).isEqualTo(0);
    assertThat(summary.path("baseline").path("missCount").asInt()).isEqualTo(0);
    assertThat(summary.path("baseline").path("strictAgreeCount").asInt()).isEqualTo(2);
    assertThat(summary.path("candidate").path("falseReturnCount").asInt()).isEqualTo(1);
    assertThat(summary.path("candidate").path("missCount").asInt()).isEqualTo(0);
    assertThat(summary.path("candidate").path("strictAgreeCount").asInt()).isEqualTo(1);
    assertThat(summary.path("falseReturnDelta").asInt()).isEqualTo(-1);
    assertThat(summary.path("missDelta").asInt()).isEqualTo(0);
  }

  private static AiReviewEvalRepository.EvalItemRecord item(
      long id,
      long annotationId,
      int version,
      String status,
      String decision,
      Double score,
      Integer tokens) {
    return new AiReviewEvalRepository.EvalItemRecord(
        id,
        annotationId,
        version,
        status,
        decision,
        score,
        null,
        null,
        null,
        null,
        null,
        tokens == null ? null : tokens / 2,
        tokens == null ? null : tokens / 2,
        tokens,
        null,
        null);
  }
}
