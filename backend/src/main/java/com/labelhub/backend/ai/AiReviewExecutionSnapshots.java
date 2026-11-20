package com.labelhub.backend.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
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

  /** 核验策略版本，与 Agent 侧约定一致。 */
  static final String VERIFICATION_POLICY_VERSION = "evidence-verification-v1";
  /** 核验输出 Schema 名，用于区分初审与核验 Prompt。 */
  static final String VERIFICATION_SCHEMA_NAME = "labelhub_ai_review_verification";
  /** Agent Runtime 的稳定错误码全集；核验失败轮只允许携带这些白名单代码。 */
  private static final Set<String> AGENT_ERROR_CODES = Set.of(
      "AGENT_CONFIG_INVALID", "AGENT_AUTH_FAILED", "AGENT_RATE_LIMITED", "AGENT_TIMEOUT",
      "AGENT_MODEL_HTTP_ERROR", "AGENT_MODEL_UNAVAILABLE", "AGENT_EMPTY_OUTPUT",
      "AGENT_OUTPUT_INVALID", "AGENT_RULE_INVALID", "AGENT_INPUT_TOO_LARGE", "AGENT_CALL_FAILED");
  private static final Set<String> ROOT_KEYS = Set.of("schemaVersion", "capturedAt", "source",
      "identity", "input", "rule", "prompt", "model", "scoring", "hashes", "attempts",
      "verification", "context");
  private static final Set<String> MODEL_KEYS = Set.of("endpoint", "useFullUrl", "model",
      "reasoningEffort", "wireApi", "timeoutMs");
  private static final Set<String> PROMPT_KEYS = Set.of("system", "user", "outputSchema",
      "outputSchemaName", "strictOutputSchema", "maxTurns");
  private static final Set<String> ATTEMPT_KEYS = Set.of("phase", "userPrompt", "userPromptHash",
      "success", "errorCode", "rawResponse", "usage", "latencyMs");
  private static final Set<String> VERIFICATION_KEYS = Set.of("policyVersion", "required",
      "status", "supported", "confidence", "reason", "evidence", "prompt", "attempts");
  private static final Set<String> V1_HASH_KEYS = Set.of("input", "rule", "prompt", "model",
      "scoring");
  private static final Set<String> V2_HASH_KEYS = Set.of("input", "rule", "prompt", "model",
      "scoring", "verification", "context");
  /** 证据引用数量上限，避免超大数组拖垮校验。 */
  private static final int MAX_EVIDENCE_ITEMS = 20;
  /** unavailable 原因上限：它应是稳定错误码/安全摘要，而不是异常堆栈。 */
  private static final int MAX_UNAVAILABLE_REASON_CHARS = 500;

  private final ObjectMapper mapper;

  AiReviewExecutionSnapshots(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  JsonNode validate(JsonNode snapshot, JsonNode expectedInput, JsonNode expectedRule,
      String modelName, String source) {
    return validate(snapshot, expectedInput, expectedRule, null, modelName, source);
  }

  /**
   * 校验快照时可携带冻结的 few-shot 上下文作为可信参照：
   * 带 context 的快照必须为 v2、context 为对象、hashes.context 匹配且与可信上下文同 canonical 哈希；
   * 无 context 时禁止孤立 hashes.context；期望有上下文时（DB/请求已冻结）缺失即拒绝。
   */
  JsonNode validate(JsonNode snapshot, JsonNode expectedInput, JsonNode expectedRule,
      JsonNode expectedContext, String modelName, String source) {
    boolean expectedContextPresent = expectedContext != null && !expectedContext.isNull();
    if (snapshot == null || snapshot.isNull()) {
      if (expectedContextPresent) {
        throw invalid();
      }
      return null;
    }
    require(snapshot.isObject() && snapshot.toString().length() <= 2_000_000);
    JsonNode versionNode = snapshot.path("schemaVersion");
    require(versionNode.isIntegralNumber());
    int version = versionNode.asInt();
    if (version == 3) {
      // v3 路由快照：先由路由策略严格校验并归一化为 v2 副本，再复用 v2 validator
      // 完成基础字段/上下文/核验段校验；成功后必须返回原 v3 快照副本，
      // 绝不把归一化副本当作历史返回。
      JsonNode normalized = AiReviewRoutingSnapshotPolicy.normalize(mapper, snapshot);
      validate(normalized, expectedInput, expectedRule, expectedContext, modelName, source);
      return snapshot.deepCopy();
    }
    onlyKeys(snapshot, ROOT_KEYS);
    // v1 不携带 verification 与 context；v2 必须携带 verification（缺失在下方核验段拒绝）。
    require(version == 1 || version == 2);
    if (version == 1) {
      require(!snapshot.has("verification"));
      require(!snapshot.has("context"));
    }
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
    onlyKeys(prompt, PROMPT_KEYS);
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
    // v2 的第六个哈希覆盖完整 verification 对象。
    onlyKeys(hashes, version == 2 ? V2_HASH_KEYS : V1_HASH_KEYS);
    for (String section : new String[]{"input", "rule", "prompt", "model"}) {
      require(hash(snapshot.get(section)).equals(hashes.path(section).asText()));
    }
    ObjectNode scoringBasis = mapper.createObjectNode();
    scoringBasis.set("policy", policy);
    scoringBasis.set("rule", snapshot.get("rule"));
    require(hash(scoringBasis).equals(hashes.path("scoring").asText()));
    validateContext(snapshot, version, hashes, expectedContext);
    // 初审 attempts 语义在 v1/v2 中保持不变：1～2 条，最后一条必须成功。
    JsonNode attempts = snapshot.path("attempts");
    require(attempts.isArray() && attempts.size() >= 1 && attempts.size() <= 2);
    validateAttempts(attempts, prompt);
    if (version == 2) {
      JsonNode verification = snapshot.get("verification");
      validateVerification(verification, snapshot.get("input"));
      require(hash(verification).equals(hashes.path("verification").asText()));
    }
    return snapshot.deepCopy();
  }

  /**
   * 上下文段：v2 可选 root.context / hashes.context。
   * 带上下文时必须是对象、版本至少 2、哈希自洽且与可信 DB/请求上下文的 canonical 哈希一致；
   * 不带上下文时禁止残留孤立哈希；可信上下文已存在（已冻结）则不允许快照缺失上下文。
   */
  private void validateContext(JsonNode snapshot, int version, JsonNode hashes,
      JsonNode expectedContext) {
    boolean hasContext = snapshot.has("context") && !snapshot.get("context").isNull();
    boolean hasContextHash = hashes.has("context");
    boolean expectedContextPresent = expectedContext != null && !expectedContext.isNull();
    if (hasContext) {
      require(version >= 2);
      require(snapshot.get("context").isObject());
      require(hasContextHash);
      require(hash(snapshot.get("context")).equals(hashes.path("context").asText()));
      require(expectedContextPresent
          && hash(snapshot.get("context")).equals(hash(expectedContext)));
    } else {
      require(!hasContextHash);
      require(!expectedContextPresent);
    }
  }

  /** 初审执行记录：phase 与 Prompt 关联、失败码白名单、最后一条成功。 */
  private void validateAttempts(JsonNode attempts, JsonNode prompt) {
    for (int i = 0; i < attempts.size(); i++) {
      JsonNode attempt = attempts.get(i);
      require(attempt.isObject());
      onlyKeys(attempt, ATTEMPT_KEYS);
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
        require(Set.of("AGENT_OUTPUT_INVALID", "AGENT_EMPTY_OUTPUT")
            .contains(attempt.path("errorCode").asText()));
      }
    }
  }

  /**
   * v2 核验段：status 决定字段形状；confirmed/disputed 的摘要必须与成功轮原始响应
   * 解码结果一致，证据引用必须能在原输入的字符串叶节点中找到。
   */
  private void validateVerification(JsonNode verification, JsonNode input) {
    require(verification != null && verification.isObject());
    onlyKeys(verification, VERIFICATION_KEYS);
    require(VERIFICATION_POLICY_VERSION.equals(verification.path("policyVersion").asText()));
    require(verification.path("required").isBoolean());
    boolean required = verification.path("required").asBoolean();
    String status = verification.path("status").asText();
    if (!required) {
      // not_required：未调用核验，所有结果字段为空值，且不允许残留尝试记录。
      require("not_required".equals(status));
      require(isExplicitNull(verification, "supported"));
      require(isExplicitNull(verification, "confidence"));
      require(isExplicitNull(verification, "reason"));
      JsonNode evidence = verification.path("evidence");
      require(evidence.isArray() && evidence.isEmpty());
      require(isExplicitNull(verification, "prompt"));
      JsonNode attempts = verification.path("attempts");
      require(attempts.isArray() && attempts.isEmpty());
      return;
    }
    require(Set.of("confirmed", "disputed", "unavailable").contains(status));
    boolean unavailable = "unavailable".equals(status);
    JsonNode attempts = verification.path("attempts");
    require(attempts.isArray());
    if (unavailable && isExplicitNull(verification, "prompt") && attempts.isEmpty()) {
      // 实际 Agent 的 Prompt 拒绝路径：核验 Prompt 被守卫拦截，未发起任何模型调用。
      require("verification_prompt_rejected".equals(verification.path("reason").asText()));
      require(isExplicitNull(verification, "supported"));
      require(isExplicitNull(verification, "confidence"));
      JsonNode evidence = verification.path("evidence");
      require(evidence.isArray() && evidence.isEmpty());
      return;
    }
    // 其余真实调用场景：核验 Prompt 是对象，且至少留有 1 条尝试记录。
    JsonNode verificationPrompt = verification.path("prompt");
    require(verificationPrompt.isObject());
    require(attempts.size() >= 1 && attempts.size() <= 2);
    onlyKeys(verificationPrompt, PROMPT_KEYS);
    require(verificationPrompt.path("system").isTextual()
        && !verificationPrompt.path("system").asText().isBlank());
    require(verificationPrompt.path("user").isTextual()
        && !verificationPrompt.path("user").asText().isBlank());
    require(verificationPrompt.path("outputSchema").isObject());
    require(VERIFICATION_SCHEMA_NAME
        .equals(verificationPrompt.path("outputSchemaName").asText()));
    require(verificationPrompt.path("strictOutputSchema").isBoolean()
        && verificationPrompt.path("strictOutputSchema").asBoolean());
    require(verificationPrompt.path("maxTurns").isIntegralNumber()
        && verificationPrompt.path("maxTurns").asInt() == 1);
    String promptUser = verificationPrompt.path("user").asText();
    int successCount = 0;
    for (int i = 0; i < attempts.size(); i++) {
      JsonNode attempt = attempts.get(i);
      require(attempt.isObject());
      onlyKeys(attempt, ATTEMPT_KEYS);
      require((i == 0 ? "initial" : "repair").equals(attempt.path("phase").asText()));
      require(attempt.path("userPrompt").isTextual());
      require(hash(attempt.get("userPrompt")).equals(attempt.path("userPromptHash").asText()));
      // 核验尝试与核验 Prompt 关联：initial 复用原文，repair 在原文后追加。
      String user = attempt.path("userPrompt").asText();
      require(i == 0 ? user.equals(promptUser) : user.startsWith(promptUser));
      require(attempt.path("success").isBoolean());
      if (attempt.path("success").asBoolean()) {
        successCount++;
        // 成功必须是最后一轮，之前失败轮才允许保留。
        require(i == attempts.size() - 1);
        require(attempt.path("rawResponse").isObject());
        require(!attempt.has("errorCode"));
      } else {
        // 核验失败轮允许 Agent 白名单错误码；修复轮只在 initial 输出非法/为空后触发。
        String code = attempt.path("errorCode").asText();
        require(AGENT_ERROR_CODES.contains(code));
        if (i == 0 && attempts.size() == 2) {
          require(Set.of("AGENT_OUTPUT_INVALID", "AGENT_EMPTY_OUTPUT").contains(code));
        }
      }
    }
    if (unavailable) {
      // 运行异常：无成功轮；0～2 条失败记录，reason 是稳定安全摘要，不回显 cause。
      require(successCount == 0);
      require(isExplicitNull(verification, "supported"));
      require(isExplicitNull(verification, "confidence"));
      String reason = verification.path("reason").asText(null);
      require(reason != null && !reason.isBlank());
      require(reason.length() <= MAX_UNAVAILABLE_REASON_CHARS);
      require(!reason.contains("://"));
      require(unavailableReasonAllowed(reason));
      JsonNode evidence = verification.path("evidence");
      require(evidence.isArray() && evidence.isEmpty());
    } else {
      require(successCount == 1);
      boolean supported = "confirmed".equals(status);
      require(verification.path("supported").isBoolean()
          && verification.path("supported").asBoolean() == supported);
      JsonNode confidence = verification.path("confidence");
      require(confidence.isNumber());
      double confidenceValue = confidence.asDouble();
      require(Double.isFinite(confidenceValue) && confidenceValue >= 0 && confidenceValue <= 1);
      require(verification.path("reason").isTextual()
          && !verification.path("reason").asText().isBlank());
      JsonNode evidence = verification.path("evidence");
      require(evidence.isArray() && evidence.size() <= MAX_EVIDENCE_ITEMS);
      for (JsonNode item : evidence) {
        require(item.isTextual() && !item.asText().isBlank());
        // 证据 strip 后必须能在原始数据/标注答案的字符串叶节点中匹配，不设最短长度门槛。
        require(evidenceInInput(input, item.asText().strip()));
      }
      if (supported) {
        require(!evidence.isEmpty());
      }
    }
    if (!unavailable) {
      // 成功轮原始响应解码后的四个输出字段必须与核验摘要一致，防止伪造 supported/confidence。
      JsonNode successAttempt = attempts.get(attempts.size() - 1);
      requireVerificationResponse(verification, successAttempt.get("rawResponse"));
    }
  }

  /** 核验模型输出的严格字段集。 */
  private static final Set<String> VERIFICATION_OUTPUT_KEYS = Set.of(
      "supported", "confidence", "reason", "evidence");

  /** 校验核验摘要与成功轮响应实际解码内容一致。 */
  private void requireVerificationResponse(JsonNode verification, JsonNode rawResponse) {
    JsonNode parsed = parseVerificationOutput(rawResponse);
    onlyKeys(parsed, VERIFICATION_OUTPUT_KEYS);
    JsonNode parsedSupported = parsed.get("supported");
    require(parsedSupported != null && parsedSupported.isBoolean()
        && parsedSupported.asBoolean() == verification.path("supported").asBoolean());
    JsonNode confidence = verification.get("confidence");
    JsonNode parsedConfidence = parsed.get("confidence");
    require(parsedConfidence != null && parsedConfidence.isNumber());
    require(confidence.isNumber() && confidence.asDouble() == parsedConfidence.asDouble());
    JsonNode parsedReason = parsed.get("reason");
    require(parsedReason != null && parsedReason.isTextual()
        && verification.path("reason").asText().equals(parsedReason.asText()));
    JsonNode evidence = verification.path("evidence");
    JsonNode parsedEvidence = parsed.get("evidence");
    require(parsedEvidence != null && parsedEvidence.isArray()
        && parsedEvidence.size() == evidence.size());
    for (int i = 0; i < evidence.size(); i++) {
      JsonNode parsedItem = parsedEvidence.get(i);
      require(parsedItem.isTextual() && evidence.get(i).asText().equals(parsedItem.asText()));
    }
  }

  /**
   * 从核验成功轮的原始响应中提取并解析模型 JSON。
   *
   * <p>支持当前 Responses 的顶层 {@code output_text} 与 {@code output[].content[].text}
   * 两种文本位置；文本解释沿用全文、Markdown 围栏、平衡对象三段策略。
   */
  private JsonNode parseVerificationOutput(JsonNode rawResponse) {
    String outputText = extractOutputText(rawResponse);
    require(outputText != null && !outputText.isBlank());
    JsonNode direct = tryReadObject(outputText.strip());
    if (direct != null) {
      return direct;
    }
    int cursor = 0;
    while (true) {
      int start = outputText.indexOf("```", cursor);
      if (start < 0) {
        break;
      }
      int contentStart = outputText.indexOf('\n', start + 3);
      if (contentStart < 0) {
        break;
      }
      int end = outputText.indexOf("```", contentStart + 1);
      if (end < 0) {
        break;
      }
      JsonNode fenced = tryReadObject(outputText.substring(contentStart + 1, end).strip());
      if (fenced != null) {
        return fenced;
      }
      cursor = end + 3;
    }
    JsonNode balanced = firstBalancedObject(outputText);
    require(balanced != null);
    return balanced;
  }

  /**
   * 与 Agent ModelOutputText 同一提取优先级：顶层 output_text（非空即取，
   * 字符串或其他 JSON 类型均兼容）→ 最后一条 message 输出 → 递归找首个文本并跳过 reasoning。
   */
  private String extractOutputText(JsonNode rawResponse) {
    JsonNode outputText = rawResponse.get("output_text");
    if (outputText != null && !outputText.isNull() && !isBlankNode(outputText)) {
      return outputText.isTextual() ? outputText.asText() : outputText.toString();
    }
    String messageText = findMessageOutputText(rawResponse.path("output"));
    if (!isBlank(messageText)) {
      return messageText;
    }
    return findFirstText(rawResponse);
  }

  private String findMessageOutputText(JsonNode output) {
    if (output == null || !output.isArray()) {
      return null;
    }
    for (int index = output.size() - 1; index >= 0; index--) {
      JsonNode item = output.get(index);
      if (!"message".equals(item.path("type").asText())) {
        continue;
      }
      JsonNode content = item.path("content");
      if (!content.isArray()) {
        continue;
      }
      StringBuilder joined = new StringBuilder();
      for (JsonNode part : content) {
        String partType = part.path("type").asText();
        if (!"output_text".equals(partType) && !"text".equals(partType)) {
          continue;
        }
        JsonNode text = part.path("text");
        if (text != null && text.isTextual() && !text.asText().isBlank()) {
          joined.append(text.asText());
        }
      }
      if (joined.length() > 0) {
        return joined.toString();
      }
    }
    return null;
  }

  /** 兜底递归：跳过 reasoning 对象，返回首个非空 text 叶节点。 */
  private String findFirstText(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (node.isObject()) {
      if ("reasoning".equals(node.path("type").asText())) {
        return null;
      }
      JsonNode text = node.get("text");
      if (text != null && text.isTextual() && !text.asText().isBlank()) {
        return text.asText();
      }
      for (JsonNode child : node) {
        String found = findFirstText(child);
        if (!isBlank(found)) {
          return found;
        }
      }
    }
    if (node.isArray()) {
      for (JsonNode child : node) {
        String found = findFirstText(child);
        if (!isBlank(found)) {
          return found;
        }
      }
    }
    return null;
  }

  private boolean isBlankNode(JsonNode node) {
    return node.isTextual() && node.asText().isBlank();
  }

  private boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private JsonNode tryReadObject(String candidate) {
    if (candidate == null || candidate.isBlank()) {
      return null;
    }
    try {
      JsonNode node = mapper.readTree(candidate);
      return node != null && node.isObject() ? node : null;
    } catch (JsonProcessingException exception) {
      return null;
    }
  }

  /** 返回文本中第一个可解析为 JSON 对象的平衡片段；结构损坏时不再从内部片段猜测。 */
  private JsonNode firstBalancedObject(String text) {
    for (int start = text.indexOf('{'); start >= 0; start = text.indexOf('{', start + 1)) {
      int end = matchingBrace(text, start);
      if (end <= start) {
        return null;
      }
      JsonNode parsed = tryReadObject(text.substring(start, end + 1));
      if (parsed != null) {
        return parsed;
      }
    }
    return null;
  }

  /** 返回与 start 处左花括号匹配的右花括号下标，未闭合时返回 -1。 */
  private int matchingBrace(String text, int start) {
    int depth = 0;
    boolean inString = false;
    boolean escaped = false;
    for (int index = start; index < text.length(); index++) {
      char current = text.charAt(index);
      if (inString) {
        if (escaped) {
          escaped = false;
        } else if (current == '\\') {
          escaped = true;
        } else if (current == '"') {
          inString = false;
        }
        continue;
      }
      if (current == '"') {
        inString = true;
      } else if (current == '{') {
        depth++;
      } else if (current == '}') {
        depth--;
        if (depth == 0) {
          return index;
        }
      }
    }
    return -1;
  }

  private boolean evidenceInInput(JsonNode input, String quote) {
    return containsQuote(input == null ? null : input.get("rawPayload"), quote)
        || containsQuote(input == null ? null : input.get("answerJson"), quote);
  }

  /** 递归查找字符串叶节点：只匹配 rawPayload/answerJson 的值文本，不匹配键名。 */
  private boolean containsQuote(JsonNode node, String quote) {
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

  /** 字段必须显式存在且为 null，缺失不算（not_required/unavailable 不允许吞字段）。 */
  private boolean isExplicitNull(JsonNode node, String field) {
    return node.has(field) && node.get(field).isNull();
  }

  /**
   * unavailable 的 reason 只允许稳定协议码：Prompt 被守卫拒绝、核验输出非法，
   * 或 verification_failed_ 拼接 Agent Runtime 错误码白名单之一。
   */
  private boolean unavailableReasonAllowed(String reason) {
    if ("verification_prompt_rejected".equals(reason)
        || "verification_output_invalid".equals(reason)) {
      return true;
    }
    if (!reason.startsWith("verification_failed_")) {
      return false;
    }
    return AGENT_ERROR_CODES.contains(reason.substring("verification_failed_".length()));
  }

  void validateIdentity(JsonNode snapshot, long taskId, long annotationId, long jobId) {
    JsonNode identity = snapshot.path("identity");
    require(Long.toString(taskId).equals(identity.path("taskId").asText()));
    require(Long.toString(annotationId).equals(identity.path("annotationId").asText()));
    require(Long.toString(jobId).equals(identity.path("jobId").asText()));
  }

  void validateResponse(JsonNode snapshot, JsonNode response) {
    if (snapshot != null && !snapshot.isNull()) {
      // 关联的是初审最后一轮成功响应；核验轮响应不属于 result.responseJson。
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
