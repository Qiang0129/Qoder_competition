package com.labelhub.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.AgentUsage;
import org.junit.jupiter.api.Test;

class AiReviewResultValidatorTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewScoringPolicy scoringPolicy = new AiReviewScoringPolicy();
  private final AiReviewResultValidator validator = new AiReviewResultValidator(scoringPolicy);

  @Test
  void acceptsValidResultAndReturnsRule() throws Exception {
    AiReviewScoringPolicy.Rule rule = validator.validate(result("ok", emptyIssues()), rule());

    assertThat(rule.dimensions()).hasSize(1);
  }

  @Test
  void rejectsBlankComment() throws Exception {
    assertOutputInvalid(result(" ", emptyIssues()));
  }

  @Test
  void rejectsHighSeverityIssueWithoutEvidence() throws Exception {
    ArrayNode issues = mapper.createArrayNode();
    issues.add(fieldIssue("high", "MISSING", "缺少内容", ""));

    assertOutputInvalid(result("ok", issues));
  }

  @Test
  void acceptsHighSeverityIssueWithEvidence() throws Exception {
    ArrayNode issues = mapper.createArrayNode();
    issues.add(fieldIssue("high", "MISSING", "缺少内容", "answer.text_1 为空"));

    validator.validate(result("ok", issues), rule());
  }

  @Test
  void rejectsInvalidSeverity() throws Exception {
    ArrayNode issues = mapper.createArrayNode();
    issues.add(fieldIssue("critical", "MISSING", "缺少内容", "证据"));

    assertOutputInvalid(result("ok", issues));
  }

  @Test
  void rejectsBlankIssueTypeAndMessage() throws Exception {
    ArrayNode issues = mapper.createArrayNode();
    issues.add(fieldIssue("high", " ", " ", "证据"));

    assertOutputInvalid(result("ok", issues));
  }

  @Test
  void rejectsNonStringArrayItem() throws Exception {
    AiReviewLlmResult invalid = new AiReviewLlmResult(
        mapper.createObjectNode().put("accuracy", 88),
        88.0,
        "PASS",
        "ok",
        mapper.createArrayNode().add(1),
        mapper.createArrayNode(),
        emptyIssues(),
        mapper.createObjectNode(),
        "model",
        1,
        AgentUsage.empty());

    assertThatThrownBy(() -> validator.validate(invalid, rule()))
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception ->
            assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.OUTPUT_INVALID));
  }

  private void assertOutputInvalid(AiReviewLlmResult result) {
    assertThatThrownBy(() -> validator.validate(result, rule()))
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception -> {
          assertThat(exception.errorCode()).isEqualTo(AgentRuntimeException.OUTPUT_INVALID);
          assertThat(exception.retryable()).isTrue();
        });
  }

  private AiReviewLlmResult result(String comment, JsonNode fieldIssues) {
    return new AiReviewLlmResult(
        mapper.createObjectNode().put("accuracy", 88),
        88.0,
        "PASS",
        comment,
        mapper.createArrayNode(),
        mapper.createArrayNode(),
        fieldIssues,
        mapper.createObjectNode(),
        "model",
        1,
        AgentUsage.empty());
  }

  private JsonNode emptyIssues() {
    return mapper.createArrayNode();
  }

  private ObjectNode fieldIssue(
      String severity,
      String issueType,
      String message,
      String evidence
  ) {
    ObjectNode issue = mapper.createObjectNode();
    issue.put("fieldName", "text_1");
    issue.put("severity", severity);
    issue.put("issueType", issueType);
    issue.put("message", message);
    issue.put("evidence", evidence);
    return issue;
  }

  private JsonNode rule() {
    ObjectNode root = mapper.createObjectNode();
    ArrayNode dimensions = root.putArray("dimensions");
    dimensions.addObject()
        .put("key", "accuracy")
        .put("weight", 1.0)
        .put("maxScore", 100);
    root.put("passThreshold", 80);
    root.put("needHumanThreshold", 70);
    return root;
  }
}
