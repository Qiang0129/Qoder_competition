package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
    for (JsonNode attempt : snapshot.path("attempts")) {
      ((ObjectNode) attempt).put("userPromptHash", hashes.hash(attempt.get("userPrompt")));
    }
  }
}
