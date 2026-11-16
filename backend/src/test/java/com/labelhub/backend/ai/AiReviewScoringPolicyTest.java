package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import java.util.List;
import org.junit.jupiter.api.Test;

class AiReviewScoringPolicyTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewScoringPolicy policy = new AiReviewScoringPolicy();

  @Test
  void computesWeightedTotalAndDecision() throws Exception {
    AiReviewScoringPolicy.Result result = policy.score(
        mapper.readTree("{\"accuracy\":80,\"completeness\":60}"),
        List.of(
            new AiReviewDimension("accuracy", "准确", 0.6, 100),
            new AiReviewDimension("completeness", "完整", 0.4, 100)),
        80,
        70);

    assertThat(result.totalScore()).isEqualTo(72.0);
    assertThat(result.decision()).isEqualTo("NEED_HUMAN_REVIEW");
  }

  @Test
  void appliesThresholdBoundaries() throws Exception {
    List<AiReviewDimension> dimensions =
        List.of(new AiReviewDimension("accuracy", "准确", 1.0, 100));

    assertThat(score(80, dimensions).decision()).isEqualTo("PASS");
    assertThat(score(79.9999, dimensions).decision()).isEqualTo("NEED_HUMAN_REVIEW");
    assertThat(score(70, dimensions).decision()).isEqualTo("NEED_HUMAN_REVIEW");
    assertThat(score(69.9999, dimensions).decision()).isEqualTo("REJECT");
  }

  @Test
  void rejectsMissingDimension() throws Exception {
    assertInvalidResult("{}", singleDimension());
  }

  @Test
  void rejectsUnknownDimension() throws Exception {
    assertInvalidResult("{\"accuracy\":80,\"overall\":90}", singleDimension());
  }

  @Test
  void rejectsOutOfRangeScore() throws Exception {
    assertInvalidResult("{\"accuracy\":101}", singleDimension());
  }

  @Test
  void rejectsInvalidWeightSum() {
    assertThatThrownBy(() -> policy.validateRule(
            List.of(
                new AiReviewDimension("accuracy", "准确", 0.6, 100),
                new AiReviewDimension("completeness", "完整", 0.3, 100)),
            80,
            70))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_RULE"));
  }

  @Test
  void rejectsInvertedThresholds() {
    assertThatThrownBy(() -> policy.validateRule(singleDimension(), 60, 80))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_RULE"));
  }

  private AiReviewScoringPolicy.Result score(
      double value,
      List<AiReviewDimension> dimensions) throws Exception {
    return policy.score(
        mapper.readTree("{\"accuracy\":" + value + "}"), dimensions, 80, 70);
  }

  private void assertInvalidResult(String scores, List<AiReviewDimension> dimensions)
      throws Exception {
    assertThatThrownBy(() -> policy.score(mapper.readTree(scores), dimensions, 80, 70))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_RESULT"));
  }

  private List<AiReviewDimension> singleDimension() {
    return List.of(new AiReviewDimension("accuracy", "准确", 1.0, 100));
  }
}
