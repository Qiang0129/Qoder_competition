package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** 最小合法的线协议样本，不依赖真实数据库或外部模型。 */
final class AiReviewExecutionSnapshotFixtures {

  private AiReviewExecutionSnapshotFixtures() {}

  static ObjectNode create(ObjectMapper mapper, JsonNode input, JsonNode rule, String source) {
    ObjectNode root = mapper.createObjectNode();
    root.put("schemaVersion", 1).put("capturedAt", "2026-11-20T08:00:00Z").put("source", source);
    root.putObject("identity");
    root.set("input", input.deepCopy());
    root.set("rule", rule.deepCopy());
    ObjectNode prompt = root.putObject("prompt");
    prompt.put("system", "按规则审核").put("user", "题目与答案")
        .put("outputSchemaName", "labelhub_ai_review_result").put("strictOutputSchema", true).put("maxTurns", 1);
    prompt.putObject("outputSchema").put("type", "object");
    root.putObject("model").put("endpoint", "https://example.test/v1/responses")
        .put("useFullUrl", false).put("model", "model").put("reasoningEffort", "high")
        .put("wireApi", "responses").put("timeoutMs", 120000);
    root.putObject("scoring").put("policyVersion", "weighted-score-v1").put("roundingDecimals", 4)
        .put("dimensionMaxScore", 100.0).put("defaultPassThreshold", 80.0).put("defaultNeedHumanThreshold", 70.0);
    ObjectNode attempt = root.putArray("attempts").addObject();
    attempt.put("phase", "initial").put("userPrompt", "题目与答案").put("success", true);
    attempt.putObject("rawResponse").put("output_text", "{}");
    refreshHashes(mapper, root);
    return root;
  }

  /** 升级为 v2：默认把证据引用补进外部 input（validate 会与它比对哈希），再同步进快照并刷新哈希。 */
  static ObjectNode withVerification(ObjectMapper mapper, ObjectNode snapshot, JsonNode input,
      ObjectNode verification) {
    return withVerification(mapper, snapshot, input, verification, true);
  }

  /** injectEvidence=false 保留原始 input，用于构造“证据不在原文”的非法样本。 */
  static ObjectNode withVerification(ObjectMapper mapper, ObjectNode snapshot, JsonNode input,
      ObjectNode verification, boolean injectEvidence) {
    snapshot.put("schemaVersion", 2);
    if (injectEvidence) {
      ensureEvidenceInInput((ObjectNode) input, verification);
      snapshot.set("input", input.deepCopy());
    }
    snapshot.set("verification", verification);
    refreshHashes(mapper, snapshot);
    return snapshot;
  }

  /** not_required 形状：未调用核验，所有结果字段为空值。 */
  static ObjectNode verificationNotRequired(ObjectMapper mapper) {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("policyVersion", "evidence-verification-v1");
    verification.put("required", false).put("status", "not_required");
    verification.putNull("supported").putNull("confidence").putNull("reason");
    verification.putArray("evidence");
    verification.putNull("prompt");
    verification.putArray("attempts");
    return verification;
  }

  /** confirmed/disputed 形状：成功轮原始响应解码后等于核验摘要。 */
  static ObjectNode verificationDecided(ObjectMapper mapper, boolean supported, double confidence,
      String reason, String... evidence) {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("policyVersion", "evidence-verification-v1");
    verification.put("required", true)
        .put("status", supported ? "confirmed" : "disputed")
        .put("supported", supported)
        .put("confidence", confidence)
        .put("reason", reason);
    ArrayNode evidenceArray = verification.putArray("evidence");
    for (String quote : evidence) {
      evidenceArray.add(quote);
    }
    ObjectNode prompt = verification.putObject("prompt");
    prompt.put("system", "按规则核验证据").put("user", "原输入与初审结果")
        .put("outputSchemaName", "labelhub_ai_review_verification")
        .put("strictOutputSchema", true).put("maxTurns", 1);
    prompt.putObject("outputSchema").put("type", "object");

    ObjectNode output = mapper.createObjectNode();
    output.put("supported", supported).put("confidence", confidence).put("reason", reason);
    ArrayNode outputEvidence = output.putArray("evidence");
    for (String quote : evidence) {
      outputEvidence.add(quote);
    }
    ObjectNode attempt = verification.putArray("attempts").addObject();
    attempt.put("phase", "initial").put("userPrompt", "原输入与初审结果").put("success", true);
    attempt.putObject("rawResponse").put("output_text", output.toString());
    attempt.putObject("usage").put("inputTokens", 5).put("outputTokens", 5).put("totalTokens", 10);
    attempt.put("latencyMs", 7);
    return verification;
  }

  /** unavailable + Prompt 被守卫拒绝的形状：未发起模型调用，prompt/attempts 均为空。 */
  static ObjectNode verificationPromptRejected(ObjectMapper mapper) {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("policyVersion", "evidence-verification-v1");
    verification.put("required", true).put("status", "unavailable");
    verification.putNull("supported").putNull("confidence");
    verification.put("reason", "verification_prompt_rejected");
    verification.putArray("evidence");
    verification.putNull("prompt");
    verification.putArray("attempts");
    return verification;
  }

  /** unavailable 形状：0～2 条失败轮，reason 是稳定错误码，不回显 cause。 */
  static ObjectNode verificationUnavailable(ObjectMapper mapper, String reason,
      String... errorCodes) {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("policyVersion", "evidence-verification-v1");
    verification.put("required", true).put("status", "unavailable");
    verification.putNull("supported").putNull("confidence").put("reason", reason);
    verification.putArray("evidence");
    ObjectNode prompt = verification.putObject("prompt");
    prompt.put("system", "按规则核验证据").put("user", "原输入与初审结果")
        .put("outputSchemaName", "labelhub_ai_review_verification")
        .put("strictOutputSchema", true).put("maxTurns", 1);
    prompt.putObject("outputSchema").put("type", "object");
    ArrayNode attempts = verification.putArray("attempts");
    for (int i = 0; i < errorCodes.length; i++) {
      ObjectNode attempt = attempts.addObject();
      attempt.put("phase", i == 0 ? "initial" : "repair")
          .put("userPrompt", i == 0 ? "原输入与初审结果" : "原输入与初审结果\n修复错误")
          .put("success", false)
          .put("errorCode", errorCodes[i]);
      attempt.putObject("usage").put("inputTokens", 5).put("outputTokens", 0).put("totalTokens", 5);
      attempt.put("latencyMs", 3);
    }
    return verification;
  }

  private static boolean containsQuote(JsonNode node, String quote) {
    if (node == null || node.isNull()) {
      return false;
    }
    if (node.isTextual()) {
      return node.asText().contains(quote);
    }
    if (node.isObject() || node.isArray()) {
      for (JsonNode child : node) {
        if (containsQuote(child, quote)) {
          return true;
        }
      }
    }
    return false;
  }

  /** 把证据引用补进外部 input 的 rawPayload（validate 会与它比对哈希），再同步进快照。 */
  private static void ensureEvidenceInInput(ObjectNode input, JsonNode verification) {
    JsonNode evidence = verification.path("evidence");
    if (!evidence.isArray() || evidence.isEmpty()) {
      return;
    }
    JsonNode rawPayload = input == null ? null : input.path("rawPayload");
    if (rawPayload == null || !rawPayload.isObject()) {
      return;
    }
    for (JsonNode quote : evidence) {
      if (!quote.isTextual() || containsQuote(rawPayload, quote.asText())) {
        continue;
      }
      // rawPayload 与 answerJson 都不含该引用时才补；避免证据已在 answerJson 中却篡改 input 哈希。
      if (containsQuote(input.path("answerJson"), quote.asText())) {
        continue;
      }
      ((ObjectNode) rawPayload).put("sample_text", quote.asText());
    }
  }

  /** 补齐指定 attempts 数组里的 userPromptHash；测试篡改后调用。 */
  static void refreshAttemptHashes(ObjectMapper mapper, JsonNode container) {
    AiReviewExecutionSnapshots hashes = new AiReviewExecutionSnapshots(mapper);
    for (JsonNode attempt : container.path("attempts")) {
      ((ObjectNode) attempt).put("userPromptHash", hashes.hash(attempt.get("userPrompt")));
    }
  }

  /** 给 v2 快照追加冻结上下文并刷新 hashes.context；调用前快照应已具备合法 verification 段。 */
  static ObjectNode withContext(ObjectMapper mapper, ObjectNode snapshot, JsonNode context) {
    snapshot.put("schemaVersion", 2);
    snapshot.set("context", context.deepCopy());
    refreshHashes(mapper, snapshot);
    return snapshot;
  }

  static void refreshHashes(ObjectMapper mapper, ObjectNode snapshot) {
    AiReviewExecutionSnapshots hashes = new AiReviewExecutionSnapshots(mapper);
    ObjectNode target = snapshot.putObject("hashes");
    for (String section : new String[]{"input", "rule", "prompt", "model"}) {
      target.put(section, hashes.hash(snapshot.get(section)));
    }
    ObjectNode scoring = mapper.createObjectNode();
    scoring.set("policy", snapshot.get("scoring"));
    scoring.set("rule", snapshot.get("rule"));
    target.put("scoring", hashes.hash(scoring));
    // verification 的哈希覆盖整个对象（含核验 attempts 的 userPromptHash），必须先补齐再计算。
    refreshAttemptHashes(mapper, snapshot.path("verification"));
    if (snapshot.path("schemaVersion").asInt(0) >= 2) {
      target.put("verification", hashes.hash(snapshot.get("verification")));
    }
    if (snapshot.has("context") && !snapshot.get("context").isNull()) {
      target.put("context", hashes.hash(snapshot.get("context")));
    }
    refreshAttemptHashes(mapper, snapshot);
  }

  /** 只重算核验段哈希，供篡改 verification 后保持其余哈希不变的测试使用。 */
  static void refreshVerificationOnly(ObjectMapper mapper, ObjectNode snapshot) {
    AiReviewExecutionSnapshots hashes = new AiReviewExecutionSnapshots(mapper);
    refreshAttemptHashes(mapper, snapshot.path("verification"));
    ((ObjectNode) snapshot.get("hashes"))
        .put("verification", hashes.hash(snapshot.get("verification")));
  }
}
