package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;

/** 验证 Agent 快照而非根据当前配置重建历史；空值用于兼容旧 Agent/旧结果。 */
final class AiReviewExecutionSnapshots {

  private static final Set<String> ROOT_KEYS = Set.of("schemaVersion", "capturedAt", "source",
      "identity", "input", "rule", "prompt", "model", "scoring", "hashes", "attempts");
  private static final Set<String> MODEL_KEYS = Set.of("endpoint", "useFullUrl", "model",
      "reasoningEffort", "wireApi", "timeoutMs");
  private final ObjectMapper mapper;

  AiReviewExecutionSnapshots(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  JsonNode validate(JsonNode snapshot, JsonNode expectedInput, JsonNode expectedRule,
      String modelName, String source) {
    if (snapshot == null || snapshot.isNull()) {
      return null;
    }
    require(snapshot.isObject() && snapshot.toString().length() <= 2_000_000);
    onlyKeys(snapshot, ROOT_KEYS);
    require(snapshot.path("schemaVersion").isIntegralNumber()
        && snapshot.path("schemaVersion").asInt() == 1);
    try {
      Instant.parse(snapshot.path("capturedAt").asText());
    } catch (RuntimeException exception) {
      throw invalid();
    }
    require(source.equals(snapshot.path("source").asText()));
    require(snapshot.path("identity").isObject());
    onlyKeys(snapshot.path("identity"), Set.of("taskId", "annotationId", "jobId"));
    if ("preview".equals(source)) {
      require(snapshot.path("identity").isEmpty());
    }
    require(snapshot.path("input").isObject() && snapshot.path("rule").isObject());
    require(hash(expectedInput).equals(hash(snapshot.get("input"))));
    require(hash(expectedRule).equals(hash(snapshot.get("rule"))));

    JsonNode model = snapshot.path("model");
    require(model.isObject());
    onlyKeys(model, MODEL_KEYS);
    require(model.path("model").isTextual() && model.path("model").asText().equals(modelName));
    require(model.path("useFullUrl").isBoolean());
    require("responses".equalsIgnoreCase(model.path("wireApi").asText()));
    require(model.path("timeoutMs").isIntegralNumber() && model.path("timeoutMs").asLong() > 0);
    require(model.path("reasoningEffort").isTextual() || model.path("reasoningEffort").isNull());
    try {
      URI endpoint = URI.create(model.path("endpoint").asText());
      require(endpoint.getHost() != null && endpoint.getRawUserInfo() == null
          && endpoint.getRawQuery() == null && endpoint.getRawFragment() == null
          && ("https".equalsIgnoreCase(endpoint.getScheme()) || "http".equalsIgnoreCase(endpoint.getScheme())));
    } catch (IllegalArgumentException exception) {
      throw invalid();
    }

    JsonNode prompt = snapshot.path("prompt");
    require(prompt.isObject());
    onlyKeys(prompt, Set.of("system", "user", "outputSchema", "outputSchemaName", "strictOutputSchema", "maxTurns"));
    require(prompt.path("system").isTextual() && !prompt.path("system").asText().isBlank());
    require(prompt.path("user").isTextual() && !prompt.path("user").asText().isBlank());
    require(prompt.path("outputSchema").isObject());
    require("labelhub_ai_review_result".equals(prompt.path("outputSchemaName").asText()));
    require(prompt.path("strictOutputSchema").isBoolean() && prompt.path("strictOutputSchema").asBoolean());
    require(prompt.path("maxTurns").isIntegralNumber() && prompt.path("maxTurns").asInt() == 1);
    JsonNode policy = snapshot.path("scoring");
    require(policy.isObject());
    onlyKeys(policy, Set.of("policyVersion", "roundingDecimals", "dimensionMaxScore",
        "defaultPassThreshold", "defaultNeedHumanThreshold"));
    require("weighted-score-v1".equals(policy.path("policyVersion").asText()));
    require(policy.path("roundingDecimals").isIntegralNumber() && policy.path("roundingDecimals").asInt() == 4);
    require(numberEquals(policy, "dimensionMaxScore", 100)
        && numberEquals(policy, "defaultPassThreshold", 80)
        && numberEquals(policy, "defaultNeedHumanThreshold", 70));
    JsonNode hashes = snapshot.path("hashes");
    require(hashes.isObject());
    onlyKeys(hashes, Set.of("input", "rule", "prompt", "model", "scoring"));
    for (String section : new String[]{"input", "rule", "prompt", "model"}) {
      require(hash(snapshot.get(section)).equals(hashes.path(section).asText()));
    }
    ObjectNode scoringBasis = mapper.createObjectNode();
    scoringBasis.set("policy", policy);
    scoringBasis.set("rule", snapshot.get("rule"));
    require(hash(scoringBasis).equals(hashes.path("scoring").asText()));
    JsonNode attempts = snapshot.path("attempts");
    require(attempts.isArray() && attempts.size() >= 1 && attempts.size() <= 2);
    for (int i = 0; i < attempts.size(); i++) {
      JsonNode attempt = attempts.get(i);
      require(attempt.isObject());
      onlyKeys(attempt, Set.of("phase", "userPrompt", "userPromptHash", "success", "errorCode",
          "rawResponse", "usage", "latencyMs"));
      require((i == 0 ? "initial" : "repair").equals(attempt.path("phase").asText()));
      require(attempt.path("userPrompt").isTextual());
      String user = attempt.path("userPrompt").asText();
      require(i == 0 ? user.equals(prompt.path("user").asText()) : user.startsWith(prompt.path("user").asText()));
      require(hash(attempt.get("userPrompt")).equals(attempt.path("userPromptHash").asText()));
      require(attempt.path("success").isBoolean());
      boolean success = i == attempts.size() - 1;
      require(attempt.path("success").asBoolean() == success);
      if (success) {
        require(attempt.path("rawResponse").isObject());
        require(!attempt.has("errorCode"));
      } else {
        require(Set.of("AGENT_OUTPUT_INVALID", "AGENT_EMPTY_OUTPUT").contains(attempt.path("errorCode").asText()));
      }
    }
    return snapshot.deepCopy();
  }

  void validateIdentity(JsonNode snapshot, long taskId, long annotationId, long jobId) {
    JsonNode identity = snapshot.path("identity");
    require(Long.toString(taskId).equals(identity.path("taskId").asText()));
    require(Long.toString(annotationId).equals(identity.path("annotationId").asText()));
    require(Long.toString(jobId).equals(identity.path("jobId").asText()));
  }

  void validateResponse(JsonNode snapshot, JsonNode response) {
    if (snapshot != null && !snapshot.isNull()) {
      JsonNode attempts = snapshot.path("attempts");
      require(hash(attempts.get(attempts.size() - 1).get("rawResponse")).equals(hash(response)));
    }
  }

  ObjectNode input(String taskTitle, JsonNode rawPayload, JsonNode answerJson, JsonNode schemaSnapshot) {
    ObjectNode input = mapper.createObjectNode();
    input.put("taskTitle", taskTitle);
    input.set("rawPayload", rawPayload == null ? mapper.nullNode() : rawPayload);
    input.set("answerJson", answerJson == null ? mapper.nullNode() : answerJson);
    input.set("schemaSnapshot", schemaSnapshot == null ? mapper.nullNode() : schemaSnapshot);
    return input;
  }

  private boolean numberEquals(JsonNode node, String field, double value) {
    return node.path(field).isNumber() && node.path(field).asDouble() == value;
  }

  private void onlyKeys(JsonNode node, Set<String> allowed) {
    node.fieldNames().forEachRemaining(key -> require(allowed.contains(key)));
  }

  private void require(boolean condition) {
    if (!condition) {
      throw invalid();
    }
  }

  private ApiException invalid() {
    // 错误正文不回显输入、Prompt、端点或可能恶意携带的凭据。
    return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_SNAPSHOT",
        "ai review execution snapshot is invalid or does not match this result");
  }

  String hash(JsonNode node) {
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(canonical(node).toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  private JsonNode canonical(JsonNode node) {
    if (node == null || node.isNull()) {
      return mapper.nullNode();
    }
    if (node.isObject()) {
      ObjectNode sorted = mapper.createObjectNode();
      TreeSet<String> keys = new TreeSet<>();
      node.fieldNames().forEachRemaining(keys::add);
      keys.forEach(key -> sorted.set(key, canonical(node.get(key))));
      return sorted;
    }
    if (node.isArray()) {
      ArrayNode array = mapper.createArrayNode();
      node.forEach(value -> array.add(canonical(value)));
      return array;
    }
    return node.deepCopy();
  }
}
