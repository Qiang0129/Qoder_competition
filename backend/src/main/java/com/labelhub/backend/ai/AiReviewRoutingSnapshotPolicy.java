package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * schemaVersion=3 的模型路由快照校验与降级策略。
 *
 * <p>v3 在 v2 基础上新增 {@code routing}、{@code hashes.routing}，初审 attempts 增加
 * {@code route}/{@code model}/{@code retryable}，核验段按需增加 {@code route}/{@code model}。
 * 本类只负责这些路由新增字段的严格白名单与语义校验，v2 原有字段仍交由
 * {@link AiReviewExecutionSnapshots} 在校验归一化副本时兜底；绝不通过删除未知键绕过 v2 校验。
 */
final class AiReviewRoutingSnapshotPolicy {

  private static final String POLICY_VERSION = "route-policy-v1";

  private static final Set<String> SAFE_MODEL_KEYS = Set.of(
      "configId", "endpoint", "useFullUrl", "model", "reasoningEffort", "wireApi", "timeoutMs");
  private static final Set<String> ROUTING_KEYS = Set.of(
      "policyVersion", "revision", "fallbackOnFailure", "verifyWithFallback",
      "primary", "fallback", "selectedRoute", "reason");
  private static final Set<String> V3_ATTEMPT_KEYS = Set.of(
      "phase", "userPrompt", "userPromptHash", "success", "errorCode", "rawResponse",
      "usage", "latencyMs", "route", "model", "retryable");
  private static final Set<String> ROUTE_NAMES = Set.of("primary", "fallback");
  private static final Set<String> REASON_NAMES = Set.of("primary_succeeded", "fallback_after_failure");
  private static final Set<String> REPAIR_CODES = Set.of("AGENT_OUTPUT_INVALID", "AGENT_EMPTY_OUTPUT");
  /** 允许出现在成功快照失败轮中的路由错误码；AUTH/CONFIG/RULE/INPUT_TOO_LARGE/CALL_FAILED 及未知码一律拒。 */
  private static final Set<String> ROUTE_FAILURE_CODES = Set.of(
      "AGENT_TIMEOUT", "AGENT_RATE_LIMITED", "AGENT_MODEL_UNAVAILABLE", "AGENT_MODEL_HTTP_ERROR",
      "AGENT_OUTPUT_INVALID", "AGENT_EMPTY_OUTPUT");

  private final AiReviewExecutionSnapshots hashes;

  private AiReviewRoutingSnapshotPolicy(ObjectMapper mapper) {
    this.hashes = new AiReviewExecutionSnapshots(mapper);
  }

  /**
   * 校验真实 v3 快照的路由新增字段，并返回可交给 v2 validator 的规范化 deep copy。
   * 调用方应只对 {@code schemaVersion == 3} 的快照调用本方法，v1/v2 保持原 validator 不变。
   */
  static JsonNode normalize(ObjectMapper mapper, JsonNode snapshot) {
    return new AiReviewRoutingSnapshotPolicy(mapper).normalize(snapshot);
  }

  private JsonNode normalize(JsonNode snapshot) {
    if (snapshot == null || snapshot.isNull() || !snapshot.isObject()) {
      throw invalid();
    }
    require(snapshot.toString().length() <= 2_000_000);
    require(snapshot.path("schemaVersion").isIntegralNumber()
        && snapshot.path("schemaVersion").asInt() == 3);

    JsonNode routing = snapshot.get("routing");
    require(routing != null && routing.isObject());
    onlyKeys(routing, ROUTING_KEYS);
    require(routing.path("policyVersion").isTextual()
        && POLICY_VERSION.equals(routing.path("policyVersion").asText()));
    require(routing.path("revision").isIntegralNumber() && routing.path("revision").asInt() > 0);
    require(routing.path("fallbackOnFailure").isBoolean());
    require(routing.path("verifyWithFallback").isBoolean());
    require(routing.path("selectedRoute").isTextual());
    require(routing.path("reason").isTextual());
    String selectedRoute = routing.path("selectedRoute").asText();
    String reason = routing.path("reason").asText();
    require(ROUTE_NAMES.contains(selectedRoute));
    require(REASON_NAMES.contains(reason));

    require(routing.has("primary"));
    JsonNode primary = routing.get("primary");
    String primaryConfigId = validateSafeModel(primary);
    require(routing.has("fallback"));
    JsonNode fallbackNode = routing.get("fallback");
    require(fallbackNode.isNull() || fallbackNode.isObject());
    JsonNode fallback = fallbackNode.isNull() ? null : fallbackNode;
    String fallbackConfigId = fallback == null ? null : validateSafeModel(fallback);

    boolean fallbackOnFailure = routing.path("fallbackOnFailure").asBoolean();
    boolean verifyWithFallback = routing.path("verifyWithFallback").asBoolean();
    if (fallbackOnFailure || verifyWithFallback) {
      require(fallback != null);
    }
    if (fallback != null) {
      requireDistinctModels(primary, fallback, primaryConfigId, fallbackConfigId);
    }

    JsonNode hashesNode = snapshot.path("hashes");
    require(hashesNode.isObject());
    require(hashesNode.path("routing").isTextual());
    require(hashesNode.path("model").isTextual());
    require(hashesNode.path("verification").isTextual());
    require(hashes.hash(routing).equals(hashesNode.path("routing").asText()));

    JsonNode rootModel = snapshot.path("model");
    validateSafeModel(rootModel);
    require(hashes.hash(rootModel).equals(hashesNode.path("model").asText()));

    JsonNode prompt = snapshot.path("prompt");
    require(prompt.isObject());
    require(prompt.path("user").isTextual() && !prompt.path("user").asText().isBlank());
    String rootUser = prompt.path("user").asText();

    JsonNode attempts = snapshot.path("attempts");
    require(attempts.isArray());
    AttemptPlan plan = validateAttempts(attempts, primary, fallback, fallbackOnFailure, rootUser);
    require(plan.selectedRoute().equals(selectedRoute));
    require(plan.reason().equals(reason));

    JsonNode selectedConfig = "fallback".equals(plan.selectedRoute()) ? fallback : primary;
    require(selectedConfig != null);
    requireCanonicalEqual(rootModel, selectedConfig);

    JsonNode verification = snapshot.path("verification");
    require(verification.isObject());
    require(verification.path("required").isBoolean());
    require(hashes.hash(verification).equals(hashesNode.path("verification").asText()));
    boolean required = verification.path("required").asBoolean();
    if (required) {
      require(verification.has("route"));
      require(verification.has("model"));
      require(verification.path("route").isTextual());
      String verificationRoute = verification.path("route").asText();
      require(ROUTE_NAMES.contains(verificationRoute));
      require((verifyWithFallback ? "fallback" : plan.selectedRoute()).equals(verificationRoute));
      JsonNode verificationModel = verification.path("model");
      validateSafeModel(verificationModel);
      JsonNode expectedConfig = "fallback".equals(verificationRoute) ? fallback : primary;
      require(expectedConfig != null);
      requireCanonicalEqual(verificationModel, expectedConfig);
    } else {
      require(!verification.has("route"));
      require(!verification.has("model"));
    }

    ObjectNode normalized = (ObjectNode) snapshot.deepCopy();
    normalized.remove("routing");
    normalized.put("schemaVersion", 2);
    ((ObjectNode) normalized.get("model")).remove("configId");
    ArrayNode normalizedAttempts = normalized.putArray("attempts");
    for (int index : plan.keptIndices()) {
      ObjectNode attempt = (ObjectNode) attempts.get(index).deepCopy();
      attempt.remove("route");
      attempt.remove("model");
      attempt.remove("retryable");
      normalizedAttempts.add(attempt);
    }
    ((ObjectNode) normalized.get("verification")).remove("route");
    ((ObjectNode) normalized.get("verification")).remove("model");
    ObjectNode normalizedHashes = (ObjectNode) normalized.get("hashes");
    normalizedHashes.remove("routing");
    normalizedHashes.put("model", hashes.hash(normalized.get("model")));
    normalizedHashes.put("verification", hashes.hash(normalized.get("verification")));
    return normalized;
  }

  /** 安全模型：严格白名单，endpoint 必须本身安全，不能剔除后接受。 */
  private String validateSafeModel(JsonNode node) {
    require(node != null && node.isObject());
    onlyKeys(node, SAFE_MODEL_KEYS);
    require(node.path("endpoint").isTextual());
    require(safeEndpoint(node.path("endpoint").asText()));
    require(node.path("useFullUrl").isBoolean());
    require(node.path("model").isTextual() && !node.path("model").asText().isBlank());
    require(node.path("reasoningEffort").isTextual() || node.path("reasoningEffort").isNull());
    require(node.path("wireApi").isTextual()
        && "responses".equalsIgnoreCase(node.path("wireApi").asText()));
    require(node.path("timeoutMs").isIntegralNumber() && node.path("timeoutMs").asLong() > 0);
    if (node.has("configId")) {
      require(node.path("configId").isTextual());
      String configId = node.path("configId").asText();
      require(positiveIntegerString(configId));
      return configId;
    }
    return null;
  }

  private void requireDistinctModels(JsonNode primary, JsonNode fallback,
      String primaryConfigId, String fallbackConfigId) {
    if (primaryConfigId != null && fallbackConfigId != null) {
      require(!primaryConfigId.equals(fallbackConfigId));
    } else if (primaryConfigId == null && fallbackConfigId == null) {
      require(!hashes.hash(primary).equals(hashes.hash(fallback)));
    }
  }

  private AttemptPlan validateAttempts(JsonNode attempts, JsonNode primary, JsonNode fallback,
      boolean fallbackOnFailure, String rootUser) {
    int size = attempts.size();
    require(size >= 1 && size <= 4);
    String[] routes = new String[size];
    String[] phases = new String[size];
    boolean[] success = new boolean[size];
    String[] codes = new String[size];
    Boolean[] retryable = new Boolean[size];

    for (int i = 0; i < size; i++) {
      JsonNode attempt = attempts.get(i);
      require(attempt.isObject());
      onlyKeys(attempt, V3_ATTEMPT_KEYS);
      require(attempt.path("phase").isTextual());
      String phase = attempt.path("phase").asText();
      require(attempt.path("userPrompt").isTextual());
      String userPrompt = attempt.path("userPrompt").asText();
      require("initial".equals(phase)
          ? userPrompt.equals(rootUser)
          : userPrompt.startsWith(rootUser));
      require(attempt.path("userPromptHash").isTextual());
      require(hashes.hash(attempt.get("userPrompt")).equals(attempt.path("userPromptHash").asText()));
      require(attempt.path("success").isBoolean());
      require(attempt.path("route").isTextual());
      routes[i] = attempt.path("route").asText();
      require(ROUTE_NAMES.contains(routes[i]));

      JsonNode attemptModel = attempt.path("model");
      validateSafeModel(attemptModel);
      JsonNode routeConfig = "primary".equals(routes[i]) ? primary : fallback;
      require(routeConfig != null);
      requireCanonicalEqual(attemptModel, routeConfig);

      phases[i] = phase;
      success[i] = attempt.path("success").asBoolean();
      if (success[i]) {
        require(attempt.path("rawResponse").isObject());
        require(!attempt.has("errorCode"));
        require(!attempt.has("retryable"));
        codes[i] = null;
        retryable[i] = null;
      } else {
        require(attempt.has("errorCode") && attempt.path("errorCode").isTextual());
        codes[i] = attempt.path("errorCode").asText();
        require(ROUTE_FAILURE_CODES.contains(codes[i]));
        require(attempt.has("retryable") && attempt.path("retryable").isBoolean());
        retryable[i] = attempt.path("retryable").asBoolean();
      }
    }

    require(success[size - 1]);
    for (int i = 0; i < size - 1; i++) {
      require(!success[i]);
    }
    // 顺序严格：主 initial 开始，不能直接跳备用。
    require("primary".equals(routes[0]) && "initial".equals(phases[0]));

    int primaryCount = 0;
    while (primaryCount < size && "primary".equals(routes[primaryCount])) {
      primaryCount++;
    }
    require(primaryCount >= 1 && primaryCount <= 2);
    // 切换后不回主，也不允许第三个模型组。
    for (int i = primaryCount; i < size; i++) {
      require("fallback".equals(routes[i]));
    }
    int fallbackCount = size - primaryCount;
    require(fallbackCount <= 2);

    // 同组 phase 严格：initial → 可选 repair。
    if (primaryCount == 2) {
      require("repair".equals(phases[1]));
    }
    if (fallbackCount >= 1) {
      require("initial".equals(phases[primaryCount]));
    }
    if (fallbackCount == 2) {
      require("repair".equals(phases[primaryCount + 1]));
    }

    // 修复轮只允许在上一轮输出非法/为空后触发。
    if (primaryCount == 2) {
      require(REPAIR_CODES.contains(codes[0]));
    }
    if (fallbackCount == 2) {
      require(REPAIR_CODES.contains(codes[primaryCount]));
    }

    // 主→备仅允许明确可切换的失败码；OUTPUT_INVALID/EMPTY_OUTPUT 必须先使用主 repair。
    if (fallbackCount > 0) {
      require(fallbackOnFailure);
      require(switchAllowed(codes[primaryCount - 1], retryable[primaryCount - 1], primaryCount));
    }
    return new AttemptPlan(primaryCount, fallbackCount);
  }

  private boolean switchAllowed(String code, boolean retryable, int primaryCount) {
    if ("AGENT_MODEL_HTTP_ERROR".equals(code)) {
      return retryable;
    }
    if (REPAIR_CODES.contains(code)) {
      return primaryCount == 2;
    }
    return true;
  }

  private boolean safeEndpoint(String value) {
    try {
      URI endpoint = URI.create(value);
      return endpoint.getHost() != null
          && endpoint.getRawUserInfo() == null
          && endpoint.getRawQuery() == null
          && endpoint.getRawFragment() == null
          && ("https".equalsIgnoreCase(endpoint.getScheme())
              || "http".equalsIgnoreCase(endpoint.getScheme()));
    } catch (IllegalArgumentException exception) {
      return false;
    }
  }

  private boolean positiveIntegerString(String value) {
    if (value == null || value.isBlank()) {
      return false;
    }
    if (!value.chars().allMatch(Character::isDigit)) {
      return false;
    }
    try {
      return Long.parseLong(value) > 0;
    } catch (NumberFormatException exception) {
      return false;
    }
  }

  private void requireCanonicalEqual(JsonNode left, JsonNode right) {
    require(hashes.hash(left).equals(hashes.hash(right)));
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

  private record AttemptPlan(int primaryCount, int fallbackCount) {

    String selectedRoute() {
      return fallbackCount > 0 ? "fallback" : "primary";
    }

    String reason() {
      return fallbackCount > 0 ? "fallback_after_failure" : "primary_succeeded";
    }

    List<Integer> keptIndices() {
      int start = fallbackCount > 0 ? primaryCount : 0;
      int count = fallbackCount > 0 ? fallbackCount : primaryCount;
      List<Integer> indices = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        indices.add(start + i);
      }
      return indices;
    }
  }
}
