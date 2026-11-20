package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 服务端可核实评测环境：只采集不涉密、后端能重建的模型安全参数与流水线策略版本。
 *
 * <p>禁止读取或返回 apiKey；timeout 不在后端可核实范围，不进入环境快照。配置缺失时明确失败，
 * 不构造默认配置。路由环境由后续批次追加，本批次不依赖。
 */
@Service
public class AiReviewEvaluationEnvironment {

  private static final List<String> SUPPORTED_REASONING_EFFORTS = List.of("low", "medium", "high", "xhigh");

  private final AiModelConfigRepository modelConfigRepository;
  private final ObjectMapper objectMapper;

  public AiReviewEvaluationEnvironment(
      AiModelConfigRepository modelConfigRepository,
      ObjectMapper objectMapper) {
    this.modelConfigRepository = modelConfigRepository;
    this.objectMapper = objectMapper;
  }

  public ObjectNode capture() {
    AiModelConfigRepository.AiModelConfigRecord config = modelConfigRepository.findActive()
        .orElseThrow(() -> new ApiException(
            HttpStatus.CONFLICT,
            "AI_MODEL_CONFIG_NOT_FOUND",
            "active model config not found"));

    ObjectNode root = objectMapper.createObjectNode();
    ObjectNode primary = root.putObject("primary");
    primary.put("configId", Long.toString(config.id()));
    primary.put("endpoint", endpoint(config.apiBaseUrl(), config.useFullUrl()));
    primary.put("useFullUrl", config.useFullUrl());
    primary.put("model", config.modelName());
    primary.put("reasoningEffort", normalizeReasoningEffort(config.reasoningEffort()));
    primary.put("wireApi", config.wireApi() == null || config.wireApi().isBlank()
        ? "responses" : config.wireApi());
    root.put("scoringPolicyVersion", "weighted-score-v1");
    root.put("verificationPolicyVersion", "evidence-verification-v1");
    root.put("retrievalVersion", "lexical-few-shot-v1");
    return root;
  }

  /** 环境快照哈希；与 {@link AiReviewExecutionSnapshots#hash} 同口径。 */
  public String hash() {
    return new AiReviewExecutionSnapshots(objectMapper).hash(capture());
  }

  private String endpoint(String apiBaseUrl, boolean useFullUrl) {
    String cleaned = stripSensitive(apiBaseUrl);
    if (useFullUrl) {
      return cleaned;
    }
    return trimTrailingSlash(cleaned) + "/responses";
  }

  private String stripSensitive(String value) {
    if (value == null || value.isBlank()) {
      throw invalidEndpoint();
    }
    URI uri;
    try {
      uri = URI.create(value);
    } catch (IllegalArgumentException exception) {
      throw invalidEndpoint();
    }
    String scheme = uri.getScheme();
    if (scheme == null || !List.of("http", "https").contains(scheme.toLowerCase(Locale.ROOT))) {
      throw invalidEndpoint();
    }
    String host = uri.getHost();
    if (host == null || host.isBlank()) {
      throw invalidEndpoint();
    }
    StringBuilder cleaned = new StringBuilder();
    cleaned.append(scheme.toLowerCase(Locale.ROOT)).append("://").append(formatHost(host));
    int port = uri.getPort();
    if (port != -1) {
      cleaned.append(':').append(port);
    }
    String rawPath = uri.getRawPath();
    cleaned.append(rawPath == null || rawPath.isBlank() ? "/" : rawPath);
    return cleaned.toString();
  }

  private String formatHost(String host) {
    if (host.contains(":") && !host.startsWith("[")) {
      return "[" + host + "]";
    }
    return host;
  }

  private ApiException invalidEndpoint() {
    return new ApiException(
        HttpStatus.BAD_REQUEST,
        "INVALID_AI_REVIEW_ENDPOINT",
        "model api endpoint is invalid");
  }

  private String trimTrailingSlash(String value) {
    String result = value;
    while (result.endsWith("/") && result.length() > "https://".length()) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }

  private String normalizeReasoningEffort(String value) {
    String normalized = value == null || value.isBlank()
        ? "high" : value.trim().toLowerCase(Locale.ROOT);
    if ("minimal".equals(normalized)) {
      return "low";
    }
    return SUPPORTED_REASONING_EFFORTS.contains(normalized) ? normalized : "high";
  }
}
