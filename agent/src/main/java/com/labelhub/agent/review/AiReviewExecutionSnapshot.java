package com.labelhub.agent.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.model.AiReviewJobClaimResponse;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.AgentTurnResult;
import com.labelhub.agent.runtime.ModelConfig;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.TreeSet;

/** 捕获实际执行条件；只按白名单写入模型参数，绝不序列化带凭据的 ModelConfig。 */
final class AiReviewExecutionSnapshot {

  private final ObjectMapper mapper;

  AiReviewExecutionSnapshot(ObjectMapper mapper) {
    this.mapper = mapper;
  }

  ObjectNode capture(ModelConfig model, String systemPrompt, String userPrompt,
      JsonNode input, JsonNode rule, JsonNode outputSchema, String schemaName,
      AiReviewJobClaimResponse job) {
    return capture(model, systemPrompt, userPrompt, input, rule, outputSchema, schemaName, job, null);
  }

  ObjectNode capture(ModelConfig model, String systemPrompt, String userPrompt,
      JsonNode input, JsonNode rule, JsonNode outputSchema, String schemaName,
      AiReviewJobClaimResponse job, JsonNode contextSnapshot) {
    ObjectNode root = baseRoot(systemPrompt, userPrompt, input, rule, outputSchema, schemaName,
        job, contextSnapshot);
    // v2：在 v1 基础上增加 verification 与 hashes.verification；attempts 仍只记录初审轮次。
    root.put("schemaVersion", 2);
    root.set("model", modelNode(model, null));
    ObjectNode hashes = (ObjectNode) root.get("hashes");
    hashes.put("model", hash(root.get("model")));
    root.putArray("attempts");
    return root;
  }

  /**
   * v3 路由快照：root.model 与 hashes.model 由编排器在初审结束后按最终成功模型回填，
   * hashes.routing 也由编排器在 selectedRoute/reason 确定后回填。这里只写入不变的骨架。
   */
  ObjectNode captureV3(String systemPrompt, String userPrompt, JsonNode input, JsonNode rule,
      JsonNode outputSchema, String schemaName, AiReviewJobClaimResponse job,
      JsonNode contextSnapshot, ObjectNode routing) {
    ObjectNode root = baseRoot(systemPrompt, userPrompt, input, rule, outputSchema, schemaName,
        job, contextSnapshot);
    root.put("schemaVersion", 3);
    root.set("routing", routing);
    root.putArray("attempts");
    return root;
  }

  /** 安全模型配置节点：固定 6 键 + 可选 configId（v3）。不序列化 apiKey，端点剔除凭据。 */
  ObjectNode modelNode(ModelConfig model, String configId) {
    ObjectNode node = mapper.createObjectNode();
    node.put("endpoint", safeEndpoint(model));
    node.put("useFullUrl", model.useFullUrl());
    node.put("model", model.model());
    node.put("reasoningEffort", model.reasoningEffort());
    node.put("wireApi", model.wireApi());
    node.put("timeoutMs", model.timeoutMs());
    if (configId != null) {
      node.put("configId", configId);
    }
    return node;
  }

  private ObjectNode baseRoot(String systemPrompt, String userPrompt, JsonNode input, JsonNode rule,
      JsonNode outputSchema, String schemaName, AiReviewJobClaimResponse job,
      JsonNode contextSnapshot) {
    ObjectNode root = mapper.createObjectNode();
    root.put("capturedAt", Instant.now().toString());
    root.put("source", job == null ? "preview" : "job");
    ObjectNode identity = root.putObject("identity");
    if (job != null) {
      identity.put("taskId", job.taskId());
      identity.put("annotationId", job.annotationId());
      if (job.job() != null) {
        identity.put("jobId", job.job().jobId());
      }
    }
    root.set("input", input.deepCopy());
    root.set("rule", rule.deepCopy());
    root.set("prompt", promptNode(systemPrompt, userPrompt, outputSchema, schemaName));

    ObjectNode scoring = root.putObject("scoring");
    scoring.put("policyVersion", "weighted-score-v1");
    scoring.put("roundingDecimals", 4);
    scoring.put("dimensionMaxScore", AiReviewScoringPolicy.DIMENSION_MAX_SCORE);
    scoring.put("defaultPassThreshold", AiReviewScoringPolicy.DEFAULT_PASS_THRESHOLD);
    scoring.put("defaultNeedHumanThreshold", AiReviewScoringPolicy.DEFAULT_NEED_HUMAN_THRESHOLD);

    ObjectNode hashes = root.putObject("hashes");
    for (String section : new String[]{"input", "rule", "prompt"}) {
      hashes.put(section, hash(root.get(section)));
    }
    ObjectNode scoringBasis = mapper.createObjectNode();
    scoringBasis.set("policy", scoring);
    scoringBasis.set("rule", root.get("rule"));
    hashes.put("scoring", hash(scoringBasis));
    if (contextSnapshot != null && !contextSnapshot.isNull()) {
      root.set("context", contextSnapshot.deepCopy());
      hashes.put("context", hash(root.get("context")));
    }
    return root;
  }

  /** 与初审 prompt 节点相同形状，核验 prompt 也按同一结构记录。 */
  ObjectNode promptNode(String systemPrompt, String userPrompt, JsonNode outputSchema, String schemaName) {
    ObjectNode prompt = mapper.createObjectNode();
    prompt.put("system", systemPrompt);
    prompt.put("user", userPrompt);
    prompt.set("outputSchema", outputSchema.deepCopy());
    prompt.put("outputSchemaName", schemaName);
    prompt.put("strictOutputSchema", true);
    prompt.put("maxTurns", 1);
    return prompt;
  }

  /** 不需核验的固定形态：字段齐全但无调用记录，历史数据可据此区分“未触发”与“缺失”。 */
  ObjectNode notRequiredVerification() {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("policyVersion", AiReviewEvidenceVerifier.POLICY_VERSION);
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

  /** 写入最终 verification 并补齐 hashes.verification；必须在所有 attempts 记录完成后调用。 */
  ObjectNode finalizeVerification(ObjectNode root, ObjectNode verification) {
    root.set("verification", verification);
    ObjectNode hashes = (ObjectNode) root.get("hashes");
    hashes.put("verification", hash(verification));
    return root;
  }

  void recordAttempt(ObjectNode container, String phase, String userPrompt,
      AgentTurnResult turn, AgentRuntimeException failure) {
    recordAttempt(container, phase, userPrompt, turn, failure, null, null, null);
  }

  /** v3 初审轮次：额外记录 route 与安全 model 节点（不含密钥）。 */
  void recordAttempt(ObjectNode container, String phase, String userPrompt,
      AgentTurnResult turn, AgentRuntimeException failure, String route,
      ModelConfig model, String configId) {
    ObjectNode attempt = ((ArrayNode) container.get("attempts")).addObject();
    if (route != null) {
      attempt.put("route", route);
      attempt.set("model", modelNode(model, configId));
    }
    attempt.put("phase", phase);
    attempt.put("userPrompt", userPrompt);
    attempt.put("userPromptHash", hash(mapper.getNodeFactory().textNode(userPrompt)));
    attempt.put("success", failure == null);
    if (failure != null) {
      attempt.put("errorCode", failure.errorCode());
      // v3 失败轮必须显式记录是否可重试，供后端路由快照策略严格校验；v2 legacy 不新增此字段。
      if (route != null) {
        attempt.put("retryable", failure.retryable());
      }
    }
    if (turn != null) {
      attempt.set("rawResponse", turn.rawResponse() == null ? mapper.nullNode() : turn.rawResponse().deepCopy());
      attempt.set("usage", mapper.valueToTree(turn.usage()));
      attempt.put("latencyMs", turn.latencyMs());
    }
  }

  /** 端点不记录 user-info、query、fragment，防止 URL 携带的鉴权资料进入审计。 */
  private String safeEndpoint(ModelConfig model) {
    try {
      URI uri = URI.create(model.baseUrl());
      if (uri.getHost() == null || !("http".equalsIgnoreCase(uri.getScheme())
          || "https".equalsIgnoreCase(uri.getScheme()))) {
        throw new IllegalArgumentException("unsupported endpoint");
      }
      String path = uri.getRawPath() == null ? "" : uri.getRawPath();
      if (!model.useFullUrl()) {
        path = path.replaceAll("/+$", "") + "/responses";
      }
      String origin = new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), null, null, null).toString();
      return origin + path;
    } catch (Exception exception) {
      // 不把原始地址或异常作为 cause 回传，避免错误路径泄漏 URL 凭据。
      throw new AgentRuntimeException(AgentRuntimeException.CONFIG_INVALID,
          "Model endpoint cannot be captured safely", null, false);
    }
  }

  String hash(JsonNode node) {
    try {
      byte[] bytes = canonical(node).toString().getBytes(StandardCharsets.UTF_8);
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 is unavailable", exception);
    }
  }

  /** 递归排序对象字段，数组保留顺序；不改变文本、数字和 null。 */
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
