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
    ObjectNode root = mapper.createObjectNode();
    root.put("schemaVersion", 1);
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
    ObjectNode prompt = root.putObject("prompt");
    prompt.put("system", systemPrompt);
    prompt.put("user", userPrompt);
    prompt.set("outputSchema", outputSchema.deepCopy());
    prompt.put("outputSchemaName", schemaName);
    prompt.put("strictOutputSchema", true);
    prompt.put("maxTurns", 1);

    ObjectNode params = root.putObject("model");
    params.put("endpoint", safeEndpoint(model));
    params.put("useFullUrl", model.useFullUrl());
    params.put("model", model.model());
    params.put("reasoningEffort", model.reasoningEffort());
    params.put("wireApi", model.wireApi());
    params.put("timeoutMs", model.timeoutMs());
    ObjectNode scoring = root.putObject("scoring");
    scoring.put("policyVersion", "weighted-score-v1");
    scoring.put("roundingDecimals", 4);
    scoring.put("dimensionMaxScore", AiReviewScoringPolicy.DIMENSION_MAX_SCORE);
    scoring.put("defaultPassThreshold", AiReviewScoringPolicy.DEFAULT_PASS_THRESHOLD);
    scoring.put("defaultNeedHumanThreshold", AiReviewScoringPolicy.DEFAULT_NEED_HUMAN_THRESHOLD);
    ObjectNode hashes = root.putObject("hashes");
    for (String section : new String[]{"input", "rule", "prompt", "model"}) {
      hashes.put(section, hash(root.get(section)));
    }
    ObjectNode scoringBasis = mapper.createObjectNode();
    scoringBasis.set("policy", scoring);
    scoringBasis.set("rule", root.get("rule"));
    hashes.put("scoring", hash(scoringBasis));
    root.putArray("attempts");
    return root;
  }

  void recordAttempt(ObjectNode root, String phase, String userPrompt,
      AgentTurnResult turn, AgentRuntimeException failure) {
    ObjectNode attempt = ((ArrayNode) root.get("attempts")).addObject();
    attempt.put("phase", phase);
    attempt.put("userPrompt", userPrompt);
    attempt.put("userPromptHash", hash(mapper.getNodeFactory().textNode(userPrompt)));
    attempt.put("success", failure == null);
    if (failure != null) {
      attempt.put("errorCode", failure.errorCode());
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
