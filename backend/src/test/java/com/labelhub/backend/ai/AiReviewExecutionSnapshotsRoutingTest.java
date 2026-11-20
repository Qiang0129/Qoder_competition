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

/**
 * 6 参数 validate 入口对 schemaVersion=3 的分发：先经 {@link AiReviewRoutingSnapshotPolicy}
 * 严格校验并归一化，再复用 v2 validator 完成基础字段/上下文/核验段校验，成功返回原 v3 副本。
 */
class AiReviewExecutionSnapshotsRoutingTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(mapper);
  private final ObjectNode input = snapshots.input("任务", mapper.createObjectNode(),
      mapper.createObjectNode().put("answer", "a"), mapper.createObjectNode());
  private final ObjectNode rule = mapper.createObjectNode().put("ruleId", "7").put("version", 1);
  private final ObjectNode context = mapper.createObjectNode().put("fewShot", "示例");

  @Test
  void acceptsV3AndReturnsOriginalRoutingAttemptsAndContextHash() {
    ObjectNode primary = safeModel("1", "model-primary");
    ObjectNode fallback = safeModel("2", "model-fallback");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", false, "AGENT_TIMEOUT", true));
    attempts.add(attempt("fallback", fallback, "initial", "题目与答案", true, null, null));
    ObjectNode root = v3Root(primary, fallback, true, false, attempts,
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper), context);

    JsonNode validated = snapshots.validate(root, input, rule, context, "model-fallback", "preview");

    assertThat(validated.path("schemaVersion").asInt()).isEqualTo(3);
    assertThat(validated.has("routing")).isTrue();
    assertThat(validated.path("routing").path("selectedRoute").asText()).isEqualTo("fallback");
    // 归一化副本只保留最终路由组；这里必须返回原 v3，含主路由失败轮与全部 attempts。
    assertThat(validated.path("attempts").size()).isEqualTo(2);
    assertThat(validated.path("attempts").get(0).path("route").asText()).isEqualTo("primary");
    assertThat(validated.path("attempts").get(0).has("retryable")).isTrue();
    assertThat(validated.path("attempts").get(1).path("route").asText()).isEqualTo("fallback");
    assertThat(validated.path("attempts").get(1).has("model")).isTrue();
    // 上下文哈希既自洽，又与可信上下文一致。
    assertThat(snapshots.hash(validated.get("context")))
        .isEqualTo(validated.path("hashes").path("context").asText())
        .isEqualTo(snapshots.hash(context));
  }

  @Test
  void rejectsV3IllegalContext() {
    ObjectNode root = primarySuccessRoot(context);

    ObjectNode tamperedContext = root.deepCopy();
    ((ObjectNode) tamperedContext.get("context")).put("fewShot", "被篡改");
    rejected(tamperedContext, context, "model-primary");

    ObjectNode badContextHash = root.deepCopy();
    ((ObjectNode) badContextHash.get("hashes")).put("context", "0".repeat(64));
    rejected(badContextHash, context, "model-primary");

    // 期望上下文已冻结时，快照缺失 context 即拒绝。
    ObjectNode missingContext = root.deepCopy();
    missingContext.remove("context");
    ((ObjectNode) missingContext.get("hashes")).remove("context");
    rejected(missingContext, context, "model-primary");

    // 快照无上下文时禁止残留孤立 hashes.context。
    ObjectNode isolatedHash = root.deepCopy();
    isolatedHash.remove("context");
    rejected(isolatedHash, null, "model-primary");
  }

  @Test
  void rejectsV3TamperedInputAndRuleHash() {
    ObjectNode root = primarySuccessRoot();

    ObjectNode badInput = root.deepCopy();
    ((ObjectNode) badInput.get("hashes")).put("input", "0".repeat(64));
    rejected(badInput, null, "model-primary");

    ObjectNode badRule = root.deepCopy();
    ((ObjectNode) badRule.get("hashes")).put("rule", "0".repeat(64));
    rejected(badRule, null, "model-primary");
  }

  @Test
  void rejectsV3TamperedRoutingHash() {
    ObjectNode root = primarySuccessRoot();
    ((ObjectNode) root.get("hashes")).put("routing", "0".repeat(64));
    rejected(root, null, "model-primary");
  }

  @Test
  void keepsV2CompatibilityThroughDispatcher() {
    ObjectNode v2 = AiReviewExecutionSnapshotFixtures.withVerification(
        mapper, AiReviewExecutionSnapshotFixtures.create(mapper, input, rule, "preview"),
        input, AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper));

    JsonNode validated = snapshots.validate(v2, input, rule, null, "model", "preview");
    assertThat(validated.path("schemaVersion").asInt()).isEqualTo(2);
    assertThat(validated.path("verification").path("status").asText()).isEqualTo("not_required");
  }

  private ObjectNode primarySuccessRoot() {
    return primarySuccessRoot(null);
  }

  private ObjectNode primarySuccessRoot(JsonNode context) {
    ObjectNode primary = safeModel("1", "model-primary");
    ArrayNode attempts = mapper.createArrayNode();
    attempts.add(attempt("primary", primary, "initial", "题目与答案", true, null, null));
    return v3Root(primary, null, false, false, attempts,
        AiReviewExecutionSnapshotFixtures.verificationNotRequired(mapper), context);
  }

  private ObjectNode v3Root(ObjectNode primary, ObjectNode fallback, boolean fallbackOnFailure,
      boolean verifyWithFallback, JsonNode attempts, JsonNode verification, JsonNode context) {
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
    if (context != null) {
      root.set("context", context.deepCopy());
    }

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

  private void refreshHashes(ObjectNode root) {
    refreshAttemptHashes(root.path("attempts"));
    refreshAttemptHashes(root.path("verification").path("attempts"));
    ObjectNode hashes = root.putObject("hashes");
    for (String section : new String[]{"input", "rule", "prompt", "model"}) {
      hashes.put(section, snapshots.hash(root.get(section)));
    }
    ObjectNode scoringBasis = mapper.createObjectNode();
    scoringBasis.set("policy", root.get("scoring"));
    scoringBasis.set("rule", root.get("rule"));
    hashes.put("scoring", snapshots.hash(scoringBasis));
    hashes.put("routing", snapshots.hash(root.get("routing")));
    hashes.put("verification", snapshots.hash(root.get("verification")));
    if (root.has("context")) {
      hashes.put("context", snapshots.hash(root.get("context")));
    }
  }

  private void refreshAttemptHashes(JsonNode attempts) {
    for (JsonNode attempt : attempts) {
      ((ObjectNode) attempt).put("userPromptHash", snapshots.hash(attempt.get("userPrompt")));
    }
  }

  private void rejected(JsonNode candidate, JsonNode expectedContext, String modelName) {
    assertThatThrownBy(() -> snapshots.validate(candidate, input, rule, expectedContext, modelName,
        "preview")).isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
          assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT");
          assertThat(exception.getMessage())
              .isEqualTo("ai review execution snapshot is invalid or does not match this result")
              .doesNotContain("private", "secret", "题目与答案");
        });
  }
}
