package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class AiReviewRoutingSnapshotPolicyTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(mapper);
  private final ObjectNode input = inputNode();
  private final ObjectNode rule = mapper.createObjectNode().put("ruleId", "7").put("version", 1);

  @Test
  void acceptsV3PrimarySuccessAndNormalizesToV2() {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, null, false, false, attempts, verificationNotRequired());

    JsonNode normalized = AiReviewRoutingSnapshotPolicy.normalize(mapper, root);
    assertThat(normalized.path("schemaVersion").asInt()).isEqualTo(2);
    assertThat(normalized.has("routing")).isFalse();
    assertThat(normalized.path("hashes").has("routing")).isFalse();
    assertThat(normalized.path("model").has("configId")).isFalse();
    assertThat(normalized.path("attempts").size()).isEqualTo(1);
    assertThat(normalized.path("attempts").get(0).has("route")).isFalse();
    assertThat(normalized.path("attempts").get(0).has("model")).isFalse();
    assertThat(normalized.path("attempts").get(0).has("retryable")).isFalse();
    assertThat(snapshots.validate(normalized, input, rule, "model-primary", "preview")).isNotNull();
  }

  @Test
  void acceptsV3PrimaryRepairAndKeepsSelectedGroup() {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_OUTPUT_INVALID", true));
    attempts.add(attempt("primary", primary, "repair", "题目与答案\n修复错误", true, null, null));
    ObjectNode root = v3Root(primary, null, false, false, attempts, verificationNotRequired());

    JsonNode normalized = AiReviewRoutingSnapshotPolicy.normalize(mapper, root);
    assertThat(normalized.path("attempts").size()).isEqualTo(2);
    assertThat(normalized.path("attempts").get(0).path("phase").asText()).isEqualTo("initial");
    assertThat(normalized.path("attempts").get(1).path("phase").asText()).isEqualTo("repair");
    assertThat(snapshots.validate(normalized, input, rule, "model-primary", "preview")).isNotNull();
  }

  @Test
  void acceptsV3FallbackAfterPrimaryFailureAndNormalizes() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_TIMEOUT", true));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());

    JsonNode normalized = AiReviewRoutingSnapshotPolicy.normalize(mapper, root);
    assertThat(normalized.path("attempts").size()).isEqualTo(1);
    assertThat(normalized.path("attempts").get(0).path("phase").asText()).isEqualTo("initial");
    assertThat(snapshots.validate(normalized, input, rule, "model-fallback", "preview")).isNotNull();
  }

  @Test
  void acceptsV3FallbackAfterPrimaryRepairOutputFailure() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_OUTPUT_INVALID", true));
    attempts.add(attempt("primary", primary, "repair", "题目与答案\n修复错误", false, "AGENT_EMPTY_OUTPUT", true));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());

    JsonNode normalized = AiReviewRoutingSnapshotPolicy.normalize(mapper, root);
    assertThat(normalized.path("attempts").size()).isEqualTo(1);
    assertThat(snapshots.validate(normalized, input, rule, "model-fallback", "preview")).isNotNull();
  }

  @Test
  void rejectsPrimaryInitialUserPromptDetachedFromPromptOnFallback() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_TIMEOUT", true));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());

    // 只替换主失败组的实际输入并自洽重算 userPromptHash；旧逻辑会因主组被丢弃而放行。
    ObjectNode tampered = (ObjectNode) root.path("attempts").get(0);
    tampered.put("userPrompt", "被替换的输入");
    tampered.put("userPromptHash", snapshots.hash(mapper.getNodeFactory().textNode("被替换的输入")));

    rejected(root);
  }

  @Test
  void rejectsPrimaryRepairUserPromptDetachedFromPromptOnFallback() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_OUTPUT_INVALID", true));
    attempts.add(attempt("primary", primary, "repair", "题目与答案\n修复错误", false, "AGENT_EMPTY_OUTPUT", true));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());

    // 主组 repair 也必须延续 root.prompt.user；这里替换为无关文本并自洽重算 hash。
    ObjectNode tampered = (ObjectNode) root.path("attempts").get(1);
    tampered.put("userPrompt", "被替换的修复输入");
    tampered.put("userPromptHash", snapshots.hash(mapper.getNodeFactory().textNode("被替换的修复输入")));

    rejected(root);
  }

  @Test
  void acceptsV3VerificationRoutingModelAndNormalizes() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    ObjectNode verification = verificationConfirmed(fallback, "fallback");
    ObjectNode root = v3Root(primary, fallback, false, true, attempts, verification);

    JsonNode normalized = AiReviewRoutingSnapshotPolicy.normalize(mapper, root);
    assertThat(normalized.path("verification").has("route")).isFalse();
    assertThat(normalized.path("verification").has("model")).isFalse();
    assertThat(snapshots.validate(normalized, input, rule, "model-primary", "preview")).isNotNull();
  }

  @Test
  void rejectsAuthFailureSwitchToFallback() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_AUTH_FAILED", false));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());
    rejected(root);
  }

  @Test
  void rejectsThirdRouteGroup() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_TIMEOUT", true));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", false, "AGENT_OUTPUT_INVALID", true));
    attempts.add(attempt("tertiary", fallback, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());
    rejected(root);
  }

  @Test
  void rejectsMoreThanTwoFallbackAttempts() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_TIMEOUT", true));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", false, "AGENT_OUTPUT_INVALID", true));
    attempts.add(attempt("fallback", fallback, "repair", "题目与答案\n修复错误", false, "AGENT_TIMEOUT", true));
    attempts.add(attempt("fallback", fallback, "repair", "题目与答案\n再次修复", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());
    rejected(root);
  }

  @Test
  void rejectsDirectFallbackJump() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());
    rejected(root);
  }

  @Test
  void rejectsReturnToPrimaryAfterFallback() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_TIMEOUT", true));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", false, "AGENT_OUTPUT_INVALID", true));
    attempts.add(attempt("primary", primary, "repair", "题目与答案\n修复错误", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());
    rejected(root);
  }

  @Test
  void rejectsRepairAfterNonOutputFailure() {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_TIMEOUT", true));
    attempts.add(attempt("primary", primary, "repair", "题目与答案\n修复错误", true, null, null));
    ObjectNode root = v3Root(primary, null, false, false, attempts, verificationNotRequired());
    rejected(root);
  }

  @Test
  void rejectsVerificationModelMismatch() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    ObjectNode verification = verificationConfirmed(safeModel("3", "wrong-model"), "fallback");
    ObjectNode root = v3Root(primary, fallback, false, true, attempts, verification);
    rejected(root);
  }

  @Test
  void rejectsVerificationRouteMismatch() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    // verifyWithFallback=true 时必须用 fallback，报 primary 即伪造。
    ObjectNode verification = verificationConfirmed(primary, "primary");
    ObjectNode root = v3Root(primary, fallback, false, true, attempts, verification);
    rejected(root);
  }

  @Test
  void rejectsTamperedRoutingHash() {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, null, false, false, attempts, verificationNotRequired());
    ((ObjectNode) root.get("hashes")).put("routing", "0".repeat(64));
    rejected(root);
  }

  @Test
  void rejectsTamperedModelHash() {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, null, false, false, attempts, verificationNotRequired());
    ((ObjectNode) root.get("hashes")).put("model", "0".repeat(64));
    rejected(root);
  }

  @Test
  void rejectsTamperedVerificationHash() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, false, true, attempts,
        verificationConfirmed(fallback, "fallback"));
    ((ObjectNode) root.get("hashes")).put("verification", "0".repeat(64));
    rejected(root);
  }

  @Test
  void rejectsCredentialFieldAndUnsafeEndpointInSafeModel() {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));

    ObjectNode credential = v3Root(primary, null, false, false, attempts, verificationNotRequired());
    ((ObjectNode) credential.path("routing").path("primary")).put("apiKey", "private");
    rejected(credential);

    for (String endpoint : new String[]{"https://user:pass@example.test/responses",
        "https://example.test/responses?key=private", "https://example.test/responses#secret",
        "ftp://example.test/responses", "https:///no-host"}) {
      ObjectNode candidate = v3Root(primary, null, false, false, attempts, verificationNotRequired());
      ((ObjectNode) candidate.path("routing").path("primary")).put("endpoint", endpoint);
      rejected(candidate);
    }
  }

  @Test
  void rejectsFallbackMissingWhenSwitchEnabled() {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, null, true, false, attempts, verificationNotRequired());
    rejected(root);
  }

  @Test
  void rejectsIdenticalPrimaryAndFallback() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts, verificationNotRequired());
    rejected(root);
  }

  @Test
  void rejectsSuccessAttemptWithErrorCodeOrRetryable() {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    ObjectNode successAttempt = attempt("primary", primary, "initial", "题目与答案", true, null, null);
    successAttempt.put("errorCode", "AGENT_TIMEOUT");
    attempts.add(successAttempt);
    ObjectNode root = v3Root(primary, null, false, false, attempts, verificationNotRequired());
    rejected(root);
  }

  private ObjectNode v3Root(ObjectNode primary, ObjectNode fallback, boolean fallbackOnFailure,
      boolean verifyWithFallback, JsonNode attempts, JsonNode verification) {
    String lastRoute = attempts.get(attempts.size() - 1).path("route").asText();
    String selectedRoute = "fallback".equals(lastRoute) ? "fallback" : "primary";
    ObjectNode selectedModel = "fallback".equals(selectedRoute) ? fallback : primary;

    ObjectNode root = mapper.createObjectNode();
    root.put("schemaVersion", 3);
    root.put("capturedAt", "2026-11-20T08:00:00Z");
    root.put("source", "preview");
    root.putObject("identity");
    root.set("input", input.deepCopy());
    root.set("rule", rule.deepCopy());
    root.set("prompt", promptNode());
    root.set("model", selectedModel.deepCopy());
    root.set("scoring", scoringNode());

    ObjectNode routing = root.putObject("routing");
    routing.put("policyVersion", "route-policy-v1");
    routing.put("revision", 1);
    routing.put("fallbackOnFailure", fallbackOnFailure);
    routing.put("verifyWithFallback", verifyWithFallback);
    routing.set("primary", primary.deepCopy());
    routing.set("fallback", fallback == null ? mapper.nullNode() : fallback.deepCopy());
    routing.put("selectedRoute", selectedRoute);
    routing.put("reason", "fallback".equals(selectedRoute)
        ? "fallback_after_failure" : "primary_succeeded");

    root.set("attempts", attempts.deepCopy());
    root.set("verification", verification.deepCopy());
    refreshHashes(root);
    return root;
  }

  private ObjectNode attempt(String route, ObjectNode model, String phase, String userPrompt,
      boolean success, String errorCode, Boolean retryable) {
    ObjectNode attempt = mapper.createObjectNode();
    attempt.put("route", route);
    attempt.set("model", model.deepCopy());
    attempt.put("phase", phase);
    attempt.put("userPrompt", userPrompt);
    attempt.put("userPromptHash", snapshots.hash(mapper.getNodeFactory().textNode(userPrompt)));
    attempt.put("success", success);
    if (success) {
      attempt.putObject("rawResponse").put("output_text", "{}");
    } else {
      attempt.put("errorCode", errorCode);
      attempt.put("retryable", retryable);
    }
    return attempt;
  }

  private ObjectNode safeModel(String configId, String modelName) {
    ObjectNode model = mapper.createObjectNode();
    if (configId != null) {
      model.put("configId", configId);
    }
    model.put("endpoint", "https://example.test/v1/responses");
    model.put("useFullUrl", false);
    model.put("model", modelName);
    model.put("reasoningEffort", "high");
    model.put("wireApi", "responses");
    model.put("timeoutMs", 120000);
    return model;
  }

  private ObjectNode verificationNotRequired() {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("policyVersion", "evidence-verification-v1");
    verification.put("required", false);
    verification.put("status", "not_required");
    verification.putNull("supported");
    verification.putNull("confidence");
    verification.putNull("reason");
    verification.putArray("evidence");
    verification.putNull("prompt");
    verification.putArray("attempts");
    return verification;
  }

  private ObjectNode verificationConfirmed(ObjectNode routeModel, String route) {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("policyVersion", "evidence-verification-v1");
    verification.put("required", true);
    verification.put("status", "confirmed");
    verification.put("supported", true);
    verification.put("confidence", 0.9);
    verification.put("reason", "证据与原文一致");
    verification.putArray("evidence").add("a");
    verification.put("route", route);
    verification.set("model", routeModel.deepCopy());

    ObjectNode prompt = verification.putObject("prompt");
    prompt.put("system", "按规则核验证据");
    prompt.put("user", "原输入与初审结果");
    prompt.put("outputSchemaName", "labelhub_ai_review_verification");
    prompt.put("strictOutputSchema", true);
    prompt.put("maxTurns", 1);
    prompt.putObject("outputSchema").put("type", "object");

    ObjectNode output = mapper.createObjectNode();
    output.put("supported", true);
    output.put("confidence", 0.9);
    output.put("reason", "证据与原文一致");
    output.putArray("evidence").add("a");

    ObjectNode attempt = verification.putArray("attempts").addObject();
    attempt.put("phase", "initial");
    attempt.put("userPrompt", "原输入与初审结果");
    attempt.put("success", true);
    attempt.putObject("rawResponse").put("output_text", output.toString());
    return verification;
  }

  private ObjectNode promptNode() {
    ObjectNode prompt = mapper.createObjectNode();
    prompt.put("system", "按规则审核");
    prompt.put("user", "题目与答案");
    prompt.put("outputSchemaName", "labelhub_ai_review_result");
    prompt.put("strictOutputSchema", true);
    prompt.put("maxTurns", 1);
    prompt.putObject("outputSchema").put("type", "object");
    return prompt;
  }

  private ObjectNode scoringNode() {
    ObjectNode scoring = mapper.createObjectNode();
    scoring.put("policyVersion", "weighted-score-v1");
    scoring.put("roundingDecimals", 4);
    scoring.put("dimensionMaxScore", 100.0);
    scoring.put("defaultPassThreshold", 80.0);
    scoring.put("defaultNeedHumanThreshold", 70.0);
    return scoring;
  }

  private ObjectNode inputNode() {
    ObjectNode input = mapper.createObjectNode();
    input.put("taskTitle", "任务");
    input.set("rawPayload", mapper.createObjectNode());
    input.set("answerJson", mapper.createObjectNode().put("answer", "a"));
    input.set("schemaSnapshot", mapper.createObjectNode());
    return input;
  }

  private void refreshHashes(ObjectNode root) {
    refreshAttemptHashes(root.path("attempts"));
    refreshAttemptHashes(root.path("verification").path("attempts"));
    ObjectNode hashes = root.putObject("hashes");
    for (String section : new String[]{"input", "rule", "prompt", "model", "scoring"}) {
      hashes.put(section, snapshots.hash(root.get(section)));
    }
    ObjectNode scoringBasis = mapper.createObjectNode();
    scoringBasis.set("policy", root.get("scoring"));
    scoringBasis.set("rule", root.get("rule"));
    hashes.put("scoring", snapshots.hash(scoringBasis));
    hashes.put("routing", snapshots.hash(root.get("routing")));
    hashes.put("verification", snapshots.hash(root.get("verification")));
  }

  private void refreshAttemptHashes(JsonNode attempts) {
    for (JsonNode attempt : attempts) {
      ((ObjectNode) attempt).put("userPromptHash", snapshots.hash(attempt.get("userPrompt")));
    }
  }

  private void rejected(JsonNode candidate) {
    assertThatThrownBy(() -> AiReviewRoutingSnapshotPolicy.normalize(mapper, candidate))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
          assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT");
          assertThat(exception.getMessage())
              .isEqualTo("ai review execution snapshot is invalid or does not match this result")
              .doesNotContain("private", "secret", "题目与答案");
        });
  }
}
