package com.labelhub.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.runtime.AgentRuntimeException;
import org.junit.jupiter.api.Test;

class AiReviewScoringPolicyTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewScoringPolicy policy = new AiReviewScoringPolicy();

  @Test
  void computesWeightedTotal() throws Exception {
    AiReviewScoringPolicy.Rule rule = policy.validateRule(singleRule(80, 70, 100));

    AiReviewScoringPolicy.Result result =
        policy.score(mapper.readTree("{\"accuracy\":72}"), rule);

    assertThat(result.totalScore()).isEqualTo(72.0);
    assertThat(result.decision()).isEqualTo("NEED_HUMAN_REVIEW");
  }

  @Test
  void computesMultiDimensionWeightedTotal() throws Exception {
    AiReviewScoringPolicy.Rule rule = policy.validateRule(twoDimensionRule(80, 70, 0.6, 0.4));

    AiReviewScoringPolicy.Result result =
        policy.score(mapper.readTree("{\"accuracy\":80,\"completeness\":60}"), rule);

    assertThat(result.totalScore()).isEqualTo(72.0);
    assertThat(result.decision()).isEqualTo("NEED_HUMAN_REVIEW");
  }

  @Test
  void appliesThresholdBoundaries() throws Exception {
    AiReviewScoringPolicy.Rule rule = policy.validateRule(singleRule(80, 70, 100));

    assertThat(score(rule, 80).decision()).isEqualTo("PASS");
    assertThat(score(rule, 79.9999).decision()).isEqualTo("NEED_HUMAN_REVIEW");
    assertThat(score(rule, 70).decision()).isEqualTo("NEED_HUMAN_REVIEW");
    assertThat(score(rule, 69.9999).decision()).isEqualTo("REJECT");
  }

  @Test
  void rejectsRuleWithInvalidWeightSum() throws Exception {
    JsonNode rule = twoDimensionRule(80, 70, 0.6, 0.3);

    assertRuleInvalid(rule);
  }

  @Test
  void rejectsRuleWithNonHundredMaxScore() throws Exception {
    ObjectNode rule = (ObjectNode) singleRule(80, 70, 5);

    assertRuleInvalid(rule);
  }

  @Test
  void rejectsRuleWithInvertedThresholds() throws Exception {
    JsonNode rule = singleRule(60, 80, 100);

    assertRuleInvalid(rule);
  }

  @Test
  void rejectsEmptyDimensions() {
    ObjectNode rule = mapper.createObjectNode();
    rule.putArray("dimensions");
    rule.put("passThreshold", 80);
    rule.put("needHumanThreshold", 70);

    assertRuleInvalid(rule);
  }

  @Test
  void rejectsMissingScoreDimension() throws Exception {
    AiReviewScoringPolicy.Rule rule = policy.validateRule(singleRule(80, 70, 100));

    assertThatThrownBy(() -> policy.score(mapper.readTree("{}"), rule))
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception -> {
          assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.OUTPUT_INVALID);
          assertThat(exception.retryable()).isTrue();
        });
  }

  @Test
  void rejectsUnknownScoreDimension() throws Exception {
    AiReviewScoringPolicy.Rule rule = policy.validateRule(singleRule(80, 70, 100));

    assertThatThrownBy(() -> policy.score(
            mapper.readTree("{\"accuracy\":80,\"overall\":90}"), rule))
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception ->
            assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.OUTPUT_INVALID));
  }

  @Test
  void rejectsOutOfRangeScore() throws Exception {
    AiReviewScoringPolicy.Rule rule = policy.validateRule(singleRule(80, 70, 100));

    assertThatThrownBy(() -> policy.score(mapper.readTree("{\"accuracy\":101}"), rule))
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception ->
            assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.OUTPUT_INVALID));
  }

  private AiReviewScoringPolicy.Result score(AiReviewScoringPolicy.Rule rule, double score) throws Exception {
    return policy.score(mapper.readTree("{\"accuracy\":" + score + "}"), rule);
  }

  private void assertRuleInvalid(JsonNode rule) {
    assertThatThrownBy(() -> policy.validateRule(rule))
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception -> {
          assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.RULE_INVALID);
          assertThat(exception.retryable()).isFalse();
        });
  }

  private ObjectNode singleRule(double pass, double need, double maxScore) {
    ObjectNode root = mapper.createObjectNode();
    ArrayNode dimensions = root.putArray("dimensions");
    dimensions.addObject()
        .put("key", "accuracy")
        .put("weight", 1.0)
        .put("maxScore", maxScore);
    root.put("passThreshold", pass);
    root.put("needHumanThreshold", need);
    return root;
  }

  private ObjectNode twoDimensionRule(
      double pass,
      double need,
      double firstWeight,
      double secondWeight
  ) {
    ObjectNode root = mapper.createObjectNode();
    ArrayNode dimensions = root.putArray("dimensions");
    dimensions.addObject()
        .put("key", "accuracy")
        .put("weight", firstWeight)
        .put("maxScore", 100);
    dimensions.addObject()
        .put("key", "completeness")
        .put("weight", secondWeight)
        .put("maxScore", 100);
    root.put("passThreshold", pass);
    root.put("needHumanThreshold", need);
    return root;
  }
}
