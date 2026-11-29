package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AiReviewModelRoutingService {

  private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final String POLICY_VERSION = "route-policy-v1";
  private static final List<String> SUPPORTED_REASONING_EFFORTS = List.of("low", "medium", "high", "xhigh");

  private final AiReviewModelRoutingRepository routingRepository;
  private final AiModelConfigRepository modelConfigRepository;
  private final AiModelConfigCrypto crypto;
  private final ObjectMapper objectMapper;

  public AiReviewModelRoutingService(
      AiReviewModelRoutingRepository routingRepository,
      AiModelConfigRepository modelConfigRepository,
      AiModelConfigCrypto crypto,
      ObjectMapper objectMapper) {
    this.routingRepository = routingRepository;
    this.modelConfigRepository = modelConfigRepository;
    this.crypto = crypto;
    this.objectMapper = objectMapper;
  }

  public AiReviewModelRoutingResponse getRouting(Authentication authentication) {
    requireModelManager(authentication);
    return readRouting();
  }

  @Transactional
  public AiReviewModelRoutingResponse updateRouting(
      Authentication authentication, AiReviewModelRoutingRequest request) {
    AuthenticatedUser operator = requireModelManager(authentication);
    ValidRouting input = validateRequest(request);
    if (input.fallbackConfigId() != null) {
      validateFallbackReference(input.fallbackConfigId());
    }

    AiReviewModelRoutingRepository.RoutingRecord current = routingRepository.findForUpdate()
        .orElseThrow(() -> configInvalid("model routing config is not initialized"));
    if (current.revision() != input.expectedRevision()) {
      throw revisionConflict();
    }
    // 获取行锁后再次校验，避免并发删除备用模型后写入已不存在的配置 ID。
    if (input.fallbackConfigId() != null) {
      validateFallbackReference(input.fallbackConfigId());
    }
    int updated = routingRepository.update(
        input.fallbackConfigId(),
        input.fallbackOnFailure(),
        input.verifyWithFallback(),
        input.expectedRevision(),
        operator.id());
    if (updated == 0) {
      throw revisionConflict();
    }
    return readRouting();
  }

  @Transactional(readOnly = true)
  public AiReviewModelRoutingRuntimeResponse getRuntimeConfig(Authentication authentication) {
    requireSystemAgent(authentication);
    RuntimeState state = resolveRuntime();
    return new AiReviewModelRoutingRuntimeResponse(
        toRuntimeModel(state.primary()),
        state.fallback() == null ? null : toRuntimeModel(state.fallback()),
        new AiReviewModelRoutingRuntimeResponse.Policy(
            POLICY_VERSION,
            state.routing().revision(),
            state.routing().fallbackOnFailure(),
            state.routing().verifyWithFallback()));
  }

  /**
   * 后端安全环境对象，供发布环境校验使用；只读，不含 Agent 本地 timeout 或密钥。
   * 默认关闭时仍包含主配置，备用配置按策略解析（关闭时为 null）。
   * 必须是 public 方法，确保跨包调用经过事务代理。
   */
  @Transactional(readOnly = true)
  public ObjectNode environment() {
    RuntimeState state = resolveRuntime();
    ObjectNode root = objectMapper.createObjectNode();
    root.put("policyVersion", POLICY_VERSION);
    root.put("revision", state.routing().revision());
    root.put("fallbackOnFailure", state.routing().fallbackOnFailure());
    root.put("verifyWithFallback", state.routing().verifyWithFallback());
    root.set("primary", safeEndpoint(state.primary()));
    root.set("fallback", state.fallback() == null ? null : safeEndpoint(state.fallback()));
    return root;
  }

  private RuntimeState resolveRuntime() {
    AiReviewModelRoutingRepository.RoutingRecord routing = routingRepository.find()
        .orElseThrow(() -> configInvalid("model routing config is not initialized"));
    AiModelConfigRepository.AiModelConfigRecord primary = modelConfigRepository.findActive()
        .orElseThrow(() -> configInvalid("active model config not found"));
    if (!"responses".equalsIgnoreCase(primary.wireApi())) {
      throw configInvalid("active model config must use the responses wire api");
    }
    if (primary.encryptedApiKey() == null || primary.encryptedApiKey().isBlank()) {
      throw configInvalid("active model config has no encrypted api key");
    }
    AiModelConfigRepository.AiModelConfigRecord fallback = resolveFallback(routing);
    return new RuntimeState(primary, fallback, routing);
  }

  private AiModelConfigRepository.AiModelConfigRecord resolveFallback(
      AiReviewModelRoutingRepository.RoutingRecord routing) {
    if (!routing.fallbackOnFailure() && !routing.verifyWithFallback()) {
      return null;
    }
    if (routing.fallbackConfigId() == null) {
      throw configInvalid("fallback model config is required when routing is enabled");
    }
    AiModelConfigRepository.AiModelConfigRecord fallback =
        modelConfigRepository.findById(routing.fallbackConfigId())
            .orElseThrow(() -> configInvalid("fallback model config not found"));
    String invalidReason = fallbackInvalidReason(fallback);
    if (invalidReason != null) {
      throw configInvalid(invalidReason);
    }
    return fallback;
  }

  private void validateFallbackReference(long fallbackConfigId) {
    AiModelConfigRepository.AiModelConfigRecord fallback =
        modelConfigRepository.findById(fallbackConfigId)
            .orElseThrow(() -> invalidRouting("fallback model config not found"));
    String invalidReason = fallbackInvalidReason(fallback);
    if (invalidReason != null) {
      throw invalidRouting(invalidReason);
    }
  }

  private String fallbackInvalidReason(AiModelConfigRepository.AiModelConfigRecord fallback) {
    if ("active".equalsIgnoreCase(fallback.status())) {
      return "active model config cannot be used as fallback";
    }
    if (fallback.encryptedApiKey() == null || fallback.encryptedApiKey().isBlank()) {
      return "fallback model config has no encrypted api key";
    }
    if (!"responses".equalsIgnoreCase(fallback.wireApi())) {
      return "fallback model config must use the responses wire api";
    }
    return null;
  }

  private AiReviewModelRoutingResponse readRouting() {
    AiReviewModelRoutingRepository.RoutingRecord record = routingRepository.find().orElse(null);
    if (record == null) {
      return new AiReviewModelRoutingResponse(null, null, false, false, 1, "");
    }
    String fallbackModelName = null;
    if (record.fallbackConfigId() != null) {
      fallbackModelName = modelConfigRepository.findById(record.fallbackConfigId())
          .map(AiModelConfigRepository.AiModelConfigRecord::modelName)
          .orElse(null);
    }
    return new AiReviewModelRoutingResponse(
        record.fallbackConfigId() == null ? null : Long.toString(record.fallbackConfigId()),
        fallbackModelName,
        record.fallbackOnFailure(),
        record.verifyWithFallback(),
        record.revision(),
        formatDateTime(record.updatedAt()));
  }

  private AiReviewModelRoutingRuntimeResponse.Model toRuntimeModel(
      AiModelConfigRepository.AiModelConfigRecord config) {
    return new AiReviewModelRoutingRuntimeResponse.Model(
        Long.toString(config.id()),
        config.apiBaseUrl(),
        config.useFullUrl(),
        config.modelName(),
        normalizeReasoningEffortForRead(config.reasoningEffort()),
        config.wireApi(),
        config.workerConcurrency(),
        decryptApiKey(config));
  }

  private String decryptApiKey(AiModelConfigRepository.AiModelConfigRecord config) {
    String apiKey = crypto.decrypt(config.encryptedApiKey());
    if (apiKey == null || apiKey.isBlank()) {
      throw configInvalid("model config api key is empty after decryption");
    }
    return apiKey;
  }

  private ObjectNode safeEndpoint(AiModelConfigRepository.AiModelConfigRecord config) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("configId", Long.toString(config.id()));
    node.put("endpoint", resolveEndpoint(config.apiBaseUrl(), config.useFullUrl()));
    node.put("useFullUrl", config.useFullUrl());
    node.put("model", config.modelName());
    node.put("reasoningEffort", normalizeReasoningEffortForRead(config.reasoningEffort()));
    node.put("wireApi", config.wireApi());
    return node;
  }

  private String resolveEndpoint(String apiBaseUrl, boolean useFullUrl) {
    try {
      if (apiBaseUrl == null || apiBaseUrl.isBlank()) {
        throw new IllegalArgumentException("unsupported endpoint");
      }
      URI uri = URI.create(trimTrailingSlash(apiBaseUrl));
      if (uri.getHost() == null
          || !("http".equalsIgnoreCase(uri.getScheme())
              || "https".equalsIgnoreCase(uri.getScheme()))) {
        throw new IllegalArgumentException("unsupported endpoint");
      }
      String path = uri.getRawPath() == null ? "" : uri.getRawPath();
      if (!useFullUrl) {
        path = path.replaceAll("/+$", "") + "/responses";
      }
      String origin = new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), null, null, null)
          .toString();
      return origin + path;
    } catch (URISyntaxException | IllegalArgumentException exception) {
      throw configInvalid("model endpoint cannot be resolved safely");
    }
  }

  /** 与 Agent AiReviewOrchestrator.trimTrailingSlash 保持一致的末尾斜杠去除语义。 */
  private String trimTrailingSlash(String value) {
    if (value == null || value.isBlank()) {
      return "";
    }
    String result = value.trim();
    while (result.endsWith("/") && result.length() > "https://".length()) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }

  private ValidRouting validateRequest(AiReviewModelRoutingRequest request) {
    if (request == null) {
      throw invalidRouting("model routing request is required");
    }
    if (request.fallbackOnFailure() == null) {
      throw invalidRouting("fallbackOnFailure is required");
    }
    if (request.verifyWithFallback() == null) {
      throw invalidRouting("verifyWithFallback is required");
    }
    if (request.expectedRevision() == null || request.expectedRevision() <= 0) {
      throw invalidRouting("expectedRevision must be a positive integer");
    }
    Long fallbackConfigId = parseOptionalId(request.fallbackConfigId());
    if ((request.fallbackOnFailure() || request.verifyWithFallback()) && fallbackConfigId == null) {
      throw invalidRouting("fallback model config is required when routing is enabled");
    }
    return new ValidRouting(
        fallbackConfigId,
        request.fallbackOnFailure(),
        request.verifyWithFallback(),
        request.expectedRevision());
  }

  private Long parseOptionalId(String value) {
    String trimmed = trimToNull(value);
    if (trimmed == null) {
      return null;
    }
    long id;
    try {
      id = Long.parseLong(trimmed);
    } catch (NumberFormatException exception) {
      throw invalidRouting("fallbackConfigId must be a positive integer");
    }
    if (id <= 0) {
      throw invalidRouting("fallbackConfigId must be a positive integer");
    }
    return id;
  }

  private String normalizeReasoningEffortForRead(String value) {
    String normalized = trimToNull(value);
    if (normalized == null) {
      return "high";
    }
    String lower = normalized.toLowerCase(Locale.ROOT);
    if ("minimal".equals(lower)) {
      return "low";
    }
    if (SUPPORTED_REASONING_EFFORTS.contains(lower)) {
      return lower;
    }
    return "high";
  }

  private AuthenticatedUser requireModelManager(Authentication authentication) {
    AuthenticatedUser principal = requirePrincipal(authentication);
    if (principal.roles().contains("system_agent")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "system_agent cannot manage model routing");
    }
    if (principal.roles().stream().noneMatch(role -> List.of("owner", "ai_reviewer").contains(role))) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "owner or ai_reviewer role is required");
    }
    return principal;
  }

  private AuthenticatedUser requireSystemAgent(Authentication authentication) {
    AuthenticatedUser principal = requirePrincipal(authentication);
    if (!principal.roles().contains("system_agent")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "system_agent role is required");
    }
    return principal;
  }

  private AuthenticatedUser requirePrincipal(Authentication authentication) {
    if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    return principal;
  }

  private ApiException invalidRouting(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_ROUTING", message);
  }

  private ApiException configInvalid(String message) {
    return new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_ROUTING_CONFIG_INVALID", message);
  }

  private ApiException revisionConflict() {
    return new ApiException(
        HttpStatus.CONFLICT,
        "AI_REVIEW_ROUTING_REVISION_CONFLICT",
        "model routing config was modified, please retry");
  }

  private String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isBlank() ? null : trimmed;
  }

  private String formatDateTime(LocalDateTime dateTime) {
    return dateTime == null ? "" : DATE_TIME.format(dateTime);
  }

  private record ValidRouting(
      Long fallbackConfigId,
      boolean fallbackOnFailure,
      boolean verifyWithFallback,
      int expectedRevision) {}

  private record RuntimeState(
      AiModelConfigRepository.AiModelConfigRecord primary,
      AiModelConfigRepository.AiModelConfigRecord fallback,
      AiReviewModelRoutingRepository.RoutingRecord routing) {}
}
