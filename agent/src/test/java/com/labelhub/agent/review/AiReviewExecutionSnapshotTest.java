package com.labelhub.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.ModelConfig;
import org.junit.jupiter.api.Test;

class AiReviewExecutionSnapshotTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewExecutionSnapshot snapshots = new AiReviewExecutionSnapshot(mapper);

  @Test
  void sortsNestedObjectKeysButPreservesArrayOrder() throws Exception {
    assertThat(snapshots.hash(mapper.readTree("{\"z\":{\"b\":2,\"a\":1},\"a\":[2,1]}")))
        .isEqualTo(snapshots.hash(mapper.readTree("{\"a\":[2,1],\"z\":{\"a\":1,\"b\":2}}")))
        .isNotEqualTo(snapshots.hash(mapper.readTree("{\"a\":[1,2],\"z\":{\"a\":1,\"b\":2}}")));
    // 固定协议向量，独立于后端验证器的实现。
    assertThat(snapshots.hash(mapper.readTree("{}")))
        .isEqualTo("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a");
  }

  @Test
  void capturesOnlySafeModelParametersAndDeepCopiesInputs() {
    ObjectNode input = mapper.createObjectNode().put("taskTitle", "任务");
    ObjectNode rule = mapper.createObjectNode().put("version", 3);
    ObjectNode schema = mapper.createObjectNode().put("type", "object");
    ObjectNode result = snapshots.capture(model("https://user:password@example.test/v1?key=secret#token"),
        "system", "user", input, rule, schema, "labelhub_ai_review_result", null);
    input.put("taskTitle", "已修改");
    rule.put("version", 4);
    schema.put("type", "array");

    assertThat(result.path("input").path("taskTitle").asText()).isEqualTo("任务");
    assertThat(result.path("rule").path("version").asInt()).isEqualTo(3);
    assertThat(result.path("prompt").path("outputSchema").path("type").asText()).isEqualTo("object");
    assertThat(result.path("model").path("endpoint").asText()).isEqualTo("https://example.test/v1/responses");
    assertThat(result.toString()).doesNotContain("sk-private", "password", "secret", "#token", "apiKey");
    // capture 阶段（初审 attempts 已记录、verification 未写入）保持 v1 的五个哈希。
    assertThat(result.path("schemaVersion").asInt()).isEqualTo(2);
    assertThat(result.path("hashes").size()).isEqualTo(5);
  }

  @Test
  void contextSnapshotIsStoredDeepCopiedAndHashed() throws Exception {
    JsonNode context = mapper.readTree("""
        {"retrievalVersion":"lexical-few-shot-v1",
         "examples":[{"sampleId":"s1","humanReviewId":"h1","itemId":"i1","score":88,
         "humanDecision":"PASS","errorTypes":[],"originalAnswer":"A","correctedAnswer":null,
         "reason":"ok","fieldChanges":[],"referenceInput":{"rawPayload":{"stem":"原文"}}}]}
        """);
    String originalHash = snapshots.hash(context);
    ObjectNode root = snapshots.capture(model("https://one.test/v1"), "system", "user",
        mapper.createObjectNode(), mapper.createObjectNode(), mapper.createObjectNode(),
        "labelhub_ai_review_result", null, context);
    ((ObjectNode) context).put("retrievalVersion", "mutated");

    assertThat(root.path("context").path("retrievalVersion").asText())
        .isEqualTo("lexical-few-shot-v1");
    assertThat(root.path("hashes").path("context").asText()).isEqualTo(originalHash);
    assertThat(root.path("hashes").size()).isEqualTo(6);

    ObjectNode verification = snapshots.notRequiredVerification();
    snapshots.finalizeVerification(root, verification);
    assertThat(root.path("hashes").size()).isEqualTo(7);
    assertThat(root.path("hashes").path("context").asText()).isEqualTo(originalHash);
  }

  @Test
  void contextHashIsFrozenAcrossFieldOrder() throws Exception {
    JsonNode context = mapper.readTree(
        "{\"examples\":[{\"sampleId\":\"s1\"}],\"retrievalVersion\":\"lexical-few-shot-v1\"}");
    JsonNode reordered = mapper.readTree(
        "{\"retrievalVersion\":\"lexical-few-shot-v1\",\"examples\":[{\"sampleId\":\"s1\"}]}");

    assertThat(snapshots.hash(context)).isEqualTo(snapshots.hash(reordered));

    ObjectNode root = snapshots.capture(model("https://one.test/v1"), "system", "user",
        mapper.createObjectNode(), mapper.createObjectNode(), mapper.createObjectNode(),
        "labelhub_ai_review_result", null, context);
    assertThat(root.path("hashes").path("context").asText()).isEqualTo(snapshots.hash(reordered));
  }

  @Test
  void emptyContextSnapshotIsStoredAndHashed() throws Exception {
    JsonNode context = mapper.readTree("{\"retrievalVersion\":\"lexical-few-shot-v1\",\"examples\":[]}");
    ObjectNode root = snapshots.capture(model("https://one.test/v1"), "system", "user",
        mapper.createObjectNode(), mapper.createObjectNode(), mapper.createObjectNode(),
        "labelhub_ai_review_result", null, context);

    assertThat(root.path("context").path("examples").isEmpty()).isTrue();
    assertThat(root.path("hashes").path("context").asText()).isEqualTo(snapshots.hash(context));
  }

  @Test
  void nullContextSnapshotKeepsV2ShapeWithoutContext() {
    ObjectNode root = snapshots.capture(model("https://one.test/v1"), "system", "user",
        mapper.createObjectNode(), mapper.createObjectNode(), mapper.createObjectNode(),
        "labelhub_ai_review_result", null);

    assertThat(root.has("context")).isFalse();
    assertThat(root.path("hashes").has("context")).isFalse();
    assertThat(root.path("hashes").size()).isEqualTo(5);
  }

  @Test
  void notRequiredVerificationHasExactShapeAndIsHashed() {
    ObjectNode root = snapshots.capture(model("https://one.test/v1"), "system", "user",
        mapper.createObjectNode(), mapper.createObjectNode(), mapper.createObjectNode(),
        "labelhub_ai_review_result", null);
    ObjectNode verification = snapshots.notRequiredVerification();

    assertThat(verification.path("policyVersion").asText()).isEqualTo("evidence-verification-v1");
    assertThat(verification.path("required").asBoolean()).isFalse();
    assertThat(verification.path("status").asText()).isEqualTo("not_required");
    assertThat(verification.path("supported").isNull()).isTrue();
    assertThat(verification.path("confidence").isNull()).isTrue();
    assertThat(verification.path("reason").isNull()).isTrue();
    assertThat(verification.path("evidence").isEmpty()).isTrue();
    assertThat(verification.path("prompt").isNull()).isTrue();
    assertThat(verification.path("attempts").isEmpty()).isTrue();

    snapshots.finalizeVerification(root, verification);
    assertThat(root.path("verification")).isEqualTo(verification);
    assertThat(root.path("hashes").path("verification").asText()).isEqualTo(snapshots.hash(verification));
    assertThat(root.path("hashes").size()).isEqualTo(6);
    // 变化的 verification 必须改变哈希。
    ObjectNode other = snapshots.notRequiredVerification();
    other.put("status", "confirmed");
    assertThat(snapshots.hash(other)).isNotEqualTo(snapshots.hash(verification));
  }

  @Test
  void verificationHashCoversWholeVerificationNode() {
    ObjectNode root = snapshots.capture(model("https://one.test/v1"), "system", "user",
        mapper.createObjectNode(), mapper.createObjectNode(), mapper.createObjectNode(),
        "labelhub_ai_review_result", null);
    ObjectNode verification = mapper.createObjectNode();
    verification.put("policyVersion", "evidence-verification-v1");
    verification.put("required", true);
    verification.put("status", "confirmed");
    snapshots.finalizeVerification(root, verification);

    assertThat(root.path("hashes").path("verification").asText())
        .isEqualTo(snapshots.hash(verification));

    // 同一 verification 内容字段顺序不同不改变哈希（规范化排序）。
    ObjectNode reordered = mapper.createObjectNode();
    reordered.put("status", "confirmed");
    reordered.put("required", true);
    reordered.put("policyVersion", "evidence-verification-v1");
    assertThat(snapshots.hash(reordered)).isEqualTo(snapshots.hash(verification));
  }

  @Test
  void changesToInputRulePromptAndModelChangeTheirHashes() {
    ObjectNode input = mapper.createObjectNode().put("answerJson", "a");
    ObjectNode rule = mapper.createObjectNode().put("version", 1);
    ObjectNode first = capture(input, rule, "user", "https://one.test/v1");
    assertThat(first.path("hashes").path("input"))
        .isNotEqualTo(capture(input.deepCopy().put("answerJson", "b"), rule, "user", "https://one.test/v1")
            .path("hashes").path("input"));
    ObjectNode changedRule = capture(input, rule.deepCopy().put("version", 2), "user", "https://one.test/v1");
    assertThat(first.path("hashes").path("rule")).isNotEqualTo(changedRule.path("hashes").path("rule"));
    assertThat(first.path("hashes").path("scoring")).isNotEqualTo(changedRule.path("hashes").path("scoring"));
    assertThat(first.path("hashes").path("prompt"))
        .isNotEqualTo(capture(input, rule, "changed", "https://one.test/v1").path("hashes").path("prompt"));
    assertThat(first.path("hashes").path("model"))
        .isNotEqualTo(capture(input, rule, "user", "https://two.test/v1").path("hashes").path("model"));
  }

  @Test
  void notRequiredVerificationHashMatchesFullNode() {
    ObjectNode root = capture(mapper.createObjectNode(), mapper.createObjectNode(),
        "user", "https://one.test/v1");
    ObjectNode verification = snapshots.notRequiredVerification();
    snapshots.finalizeVerification(root, verification);

    assertThat(root.path("hashes").path("verification").asText())
        .isEqualTo(snapshots.hash(verification));
  }

  @Test
  void unsafeEndpointFailsWithoutEchoingCredentials() {
    assertThatThrownBy(() -> capture(mapper.createObjectNode(), mapper.createObjectNode(),
        "user", "not-a-url?key=private"))
        .isInstanceOf(AgentRuntimeException.class)
        .hasMessage("Model endpoint cannot be captured safely")
        .hasNoCause();
  }

  @Test
  void preservesEncodedEndpointPathsAndFullUrlMode() {
    ModelConfig model = new ModelConfig("https://example.test/deployments/model%2Fone/responses?api-version=v1",
        true, "sk-private", "model", null, "responses", 120000);
    ObjectNode root = snapshots.capture(model, "system", "user", mapper.createObjectNode(),
        mapper.createObjectNode(), mapper.createObjectNode(), "labelhub_ai_review_result", null);
    assertThat(root.path("model").path("endpoint").asText())
        .isEqualTo("https://example.test/deployments/model%2Fone/responses");
    assertThat(root.path("model").path("reasoningEffort").isNull()).isTrue();
  }

  @Test
  void captureV3KeepsRoutingAndLeavesModelForOrchestrator() {
    ModelConfig primary = model("https://primary.test/v1");
    ObjectNode routing = mapper.createObjectNode();
    routing.put("policyVersion", "route-policy-v1");
    routing.put("revision", 3);
    routing.put("fallbackOnFailure", false);
    routing.put("verifyWithFallback", false);
    routing.set("primary", snapshots.modelNode(primary, "cfg-1"));
    routing.putNull("fallback");

    ObjectNode root = snapshots.captureV3("system", "user", mapper.createObjectNode(),
        mapper.createObjectNode(), mapper.createObjectNode(), "labelhub_ai_review_result", null,
        null, routing);

    assertThat(root.path("schemaVersion").asInt()).isEqualTo(3);
    assertThat(root.path("routing").path("primary").path("configId").asText()).isEqualTo("cfg-1");
    assertThat(root.path("routing").path("primary").path("endpoint").asText())
        .isEqualTo("https://primary.test/v1/responses");
    assertThat(root.path("routing").path("fallback").isNull()).isTrue();
    // root.model 与 hashes.model/routing 由编排器在初审结束后回填。
    assertThat(root.has("model")).isFalse();
    assertThat(root.path("hashes").has("model")).isFalse();
    assertThat(root.path("hashes").has("routing")).isFalse();
  }

  @Test
  void recordAttemptV3AddsRouteAndSafeModel() {
    ObjectNode container = mapper.createObjectNode();
    container.putArray("attempts");
    ModelConfig model = new ModelConfig("https://user:pass@one.test/v1?key=secret#frag", false,
        "sk-key", "model", "high", "responses", 120000);
    snapshots.recordAttempt(container, "initial", "user", null,
        new AgentRuntimeException(AgentRuntimeException.TIMEOUT, "timeout"), "primary", model,
        "cfg-1");

    JsonNode attempt = container.path("attempts").get(0);
    assertThat(attempt.path("route").asText()).isEqualTo("primary");
    assertThat(attempt.path("model").path("endpoint").asText())
        .isEqualTo("https://one.test/v1/responses");
    assertThat(attempt.path("model").path("configId").asText()).isEqualTo("cfg-1");
    assertThat(attempt.toString()).doesNotContain("sk-key", "secret", "#frag", "user:pass");
  }

  @Test
  void recordAttemptV3FailureCarriesRetryableFromException() {
    ObjectNode container = mapper.createObjectNode();
    container.putArray("attempts");
    ModelConfig model = model("https://one.test/v1");

    snapshots.recordAttempt(container, "initial", "user", null,
        new AgentRuntimeException(AgentRuntimeException.TIMEOUT, "timeout"), "primary", model, "cfg-1");
    snapshots.recordAttempt(container, "initial", "user", null,
        new AgentRuntimeException(AgentRuntimeException.AUTH_FAILED, "unauthorized"), "primary",
        model, "cfg-1");

    JsonNode transientAttempt = container.path("attempts").get(0);
    JsonNode authAttempt = container.path("attempts").get(1);
    assertThat(transientAttempt.path("errorCode").asText()).isEqualTo(AgentRuntimeException.TIMEOUT);
    assertThat(transientAttempt.path("retryable").asBoolean()).isTrue();
    assertThat(authAttempt.path("errorCode").asText()).isEqualTo(AgentRuntimeException.AUTH_FAILED);
    assertThat(authAttempt.path("retryable").asBoolean()).isFalse();
  }

  @Test
  void recordAttemptLegacyFailureDoesNotCarryRetryable() {
    ObjectNode container = mapper.createObjectNode();
    container.putArray("attempts");
    snapshots.recordAttempt(container, "initial", "user", null,
        new AgentRuntimeException(AgentRuntimeException.TIMEOUT, "timeout"));

    JsonNode attempt = container.path("attempts").get(0);
    assertThat(attempt.path("errorCode").asText()).isEqualTo(AgentRuntimeException.TIMEOUT);
    assertThat(attempt.has("retryable")).isFalse();
  }

  @Test
  void recordAttemptV3SuccessOmitsErrorCodeAndRetryable() {
    ObjectNode container = mapper.createObjectNode();
    container.putArray("attempts");
    snapshots.recordAttempt(container, "initial", "user", null, null, "primary",
        model("https://one.test/v1"), "cfg-1");

    JsonNode attempt = container.path("attempts").get(0);
    assertThat(attempt.path("success").asBoolean()).isTrue();
    assertThat(attempt.has("errorCode")).isFalse();
    assertThat(attempt.has("retryable")).isFalse();
  }

  private ObjectNode capture(ObjectNode input, ObjectNode rule, String user, String endpoint) {
    return snapshots.capture(model(endpoint), "system", user, input, rule,
        mapper.createObjectNode(), "labelhub_ai_review_result", null);
  }

  private ModelConfig model(String endpoint) {
    return new ModelConfig(endpoint, false, "sk-private", "model", "high", "responses", 120000);
  }
}
