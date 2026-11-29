package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Service
public class AiModelConfigService {

  private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final List<String> SUPPORTED_REASONING_EFFORTS = List.of("low", "medium", "high", "xhigh");

  private final AiModelConfigRepository repository;
  private final AiReviewModelRoutingRepository routingRepository;
  private final AiModelConfigCrypto crypto;

  public AiModelConfigService(
      AiModelConfigRepository repository,
      AiReviewModelRoutingRepository routingRepository,
      AiModelConfigCrypto crypto) {
    this.repository = repository;
    this.routingRepository = routingRepository;
    this.crypto = crypto;
  }

  public AiModelConfigResponse getConfig(Authentication authentication) {
    requireModelManager(authentication);
    return repository.findActive()
        .map(this::toResponse)
        .orElse(null);
  }

  public List<AiModelConfigResponse> listConfigs(Authentication authentication) {
    requireModelManager(authentication);
    return repository.findAll().stream()
        .map(this::toResponse)
        .toList();
  }

  @Transactional
  public AiModelConfigResponse saveConfig(Authentication authentication, AiModelConfigRequest request) {
    AuthenticatedUser operator = requireModelManager(authentication);
    ValidConfig input = validateConfig(request);
    AiModelConfigRepository.AiModelConfigRecord existing = repository.findActive().orElse(null);
    String encryptedApiKey;
    String apiKeyMask;
    if (input.apiKey() == null || input.apiKey().isBlank()) {
      if (existing == null || existing.encryptedApiKey() == null || existing.encryptedApiKey().isBlank()) {
        throw new ApiException(
            HttpStatus.BAD_REQUEST,
            "AI_MODEL_API_KEY_REQUIRED",
            "api key is required for the first model config");
      }
      requireUnchangedKeyEndpoint(existing, input.apiBaseUrl(), input.useFullUrl());
      encryptedApiKey = existing.encryptedApiKey();
      apiKeyMask = existing.apiKeyMask();
    } else {
      encryptedApiKey = crypto.encrypt(input.apiKey());
      apiKeyMask = maskApiKey(input.apiKey());
    }

    long configId;
    if (existing == null) {
      configId = repository.insertActive(
          input.providerName(),
          input.notes(),
          input.licenseUrl(),
          input.apiBaseUrl(),
          input.useFullUrl(),
          input.modelName(),
          input.reasoningEffort(),
          input.wireApi(),
          input.workerConcurrency(),
          encryptedApiKey,
          apiKeyMask,
          operator.id());
    } else {
      int updated = repository.updateActive(
          existing.id(),
          input.providerName(),
          input.notes(),
          input.licenseUrl(),
          input.apiBaseUrl(),
          input.useFullUrl(),
          input.modelName(),
          input.reasoningEffort(),
          input.wireApi(),
          input.workerConcurrency(),
          encryptedApiKey,
          apiKeyMask,
          operator.id());
      if (updated == 0) {
        throw new ApiException(HttpStatus.CONFLICT, "AI_MODEL_CONFIG_CHANGED", "model config changed, please retry");
      }
      configId = existing.id();
    }

    return repository.findActive()
        .map(this::toResponse)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MODEL_CONFIG_NOT_FOUND", "model config not found"));
  }

  @Transactional
  public AiModelConfigResponse createConfig(Authentication authentication, AiModelConfigRequest request) {
    AuthenticatedUser operator = requireModelManager(authentication);
    ValidConfig input = validateConfig(request);
    if (input.apiKey() == null || input.apiKey().isBlank()) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "AI_MODEL_API_KEY_REQUIRED",
          "api key is required for a new model config");
    }
    String encryptedApiKey = crypto.encrypt(input.apiKey());
    String apiKeyMask = maskApiKey(input.apiKey());
    String status = repository.findActive().isPresent() ? "inactive" : "active";
    long configId = repository.insert(
        input.providerName(),
        input.notes(),
        input.licenseUrl(),
        input.apiBaseUrl(),
        input.useFullUrl(),
        input.modelName(),
        input.reasoningEffort(),
        input.wireApi(),
        input.workerConcurrency(),
        encryptedApiKey,
        apiKeyMask,
        status,
        operator.id());
    return repository.findById(configId)
        .map(this::toResponse)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MODEL_CONFIG_NOT_FOUND", "model config not found"));
  }

  @Transactional
  public AiModelConfigResponse updateConfig(Authentication authentication, long configId, AiModelConfigRequest request) {
    AuthenticatedUser operator = requireModelManager(authentication);
    ValidConfig input = validateConfig(request);
    AiModelConfigRepository.AiModelConfigRecord existing = repository.findById(configId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_MODEL_CONFIG_NOT_FOUND",
            "model config not found"));
    String encryptedApiKey;
    String apiKeyMask;
    if (input.apiKey() == null || input.apiKey().isBlank()) {
      if (existing.encryptedApiKey() == null || existing.encryptedApiKey().isBlank()) {
        throw new ApiException(
            HttpStatus.BAD_REQUEST,
            "AI_MODEL_API_KEY_REQUIRED",
            "api key is required for this model config");
      }
      requireUnchangedKeyEndpoint(existing, input.apiBaseUrl(), input.useFullUrl());
      encryptedApiKey = existing.encryptedApiKey();
      apiKeyMask = existing.apiKeyMask();
    } else {
      encryptedApiKey = crypto.encrypt(input.apiKey());
      apiKeyMask = maskApiKey(input.apiKey());
    }

    int updated = repository.update(
        existing.id(),
        input.providerName(),
        input.notes(),
        input.licenseUrl(),
        input.apiBaseUrl(),
        input.useFullUrl(),
        input.modelName(),
        input.reasoningEffort(),
        input.wireApi(),
        input.workerConcurrency(),
        encryptedApiKey,
        apiKeyMask,
        operator.id());
    if (updated == 0) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_MODEL_CONFIG_CHANGED", "model config changed, please retry");
    }
    return repository.findById(configId)
        .map(this::toResponse)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MODEL_CONFIG_NOT_FOUND", "model config not found"));
  }

  @Transactional
  public void deleteConfig(Authentication authentication, long configId) {
    AuthenticatedUser operator = requireModelManager(authentication);
    AiReviewModelRoutingRepository.RoutingRecord routing = routingRepository.findForUpdate()
        .orElseThrow(() -> new ApiException(
            HttpStatus.CONFLICT,
            "AI_REVIEW_ROUTING_CONFIG_INVALID",
            "model routing config is not initialized"));
    AiModelConfigRepository.AiModelConfigRecord existing = repository.findById(configId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_MODEL_CONFIG_NOT_FOUND",
            "model config not found"));

    // 删除备用配置时同步关闭依赖它的路由策略，避免保留“已启用但没有备用模型”的无效路由。
    if (routing.fallbackConfigId() != null && routing.fallbackConfigId() == configId) {
      int updated = routingRepository.update(null, false, false, routing.revision(), operator.id());
      if (updated == 0) {
        throw new ApiException(
            HttpStatus.CONFLICT,
            "AI_REVIEW_ROUTING_REVISION_CONFLICT",
            "model routing config was modified, please retry");
      }
    }

    if (repository.delete(configId) == 0) {
      throw new ApiException(HttpStatus.NOT_FOUND, "AI_MODEL_CONFIG_NOT_FOUND", "model config not found");
    }
  }

  @Transactional
  public AiModelConfigResponse activateConfig(Authentication authentication, long configId) {
    AuthenticatedUser operator = requireModelManager(authentication);
    repository.findById(configId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_MODEL_CONFIG_NOT_FOUND",
            "model config not found"));
    int updated = repository.activate(configId, operator.id());
    if (updated == 0) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_MODEL_CONFIG_CHANGED", "model config changed, please retry");
    }
    return repository.findById(configId)
        .map(this::toResponse)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_MODEL_CONFIG_NOT_FOUND", "model config not found"));
  }

  public AiModelModelsResponse listModels(Authentication authentication, AiModelModelsRequest request) {
    requireModelManager(authentication);
    ModelConnection connection = resolveModelConnection(request);
    String modelsUrl = buildModelsUrl(connection.apiBaseUrl(), connection.useFullUrl());
    try {
      JsonNode response = buildProviderClient(connection.apiKey()).get()
          .uri(modelsUrl)
          .retrieve()
          .body(JsonNode.class);
      return new AiModelModelsResponse(parseModelIds(response));
    } catch (RestClientResponseException exception) {
      throw new ApiException(
          HttpStatus.BAD_GATEWAY,
          "AI_MODEL_LIST_FAILED",
          "model provider returned " + exception.getStatusCode().value());
    } catch (ApiException exception) {
      throw exception;
    } catch (Exception exception) {
      throw new ApiException(
          HttpStatus.BAD_GATEWAY,
          "AI_MODEL_LIST_FAILED",
          "model provider request failed");
    }
  }

  public AiModelConfigRuntimeResponse getRuntimeConfig(Authentication authentication) {
    requireSystemAgent(authentication);
    AiModelConfigRepository.AiModelConfigRecord config = repository.findActive()
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_MODEL_CONFIG_NOT_FOUND",
            "active model config not found"));
    return new AiModelConfigRuntimeResponse(
        config.apiBaseUrl(),
        config.useFullUrl(),
        config.modelName(),
        normalizeReasoningEffortForRead(config.reasoningEffort()),
        config.wireApi(),
        config.workerConcurrency(),
        crypto.decrypt(config.encryptedApiKey()));
  }

  private ModelConnection resolveModelConnection(AiModelModelsRequest request) {
    String requestBaseUrl = normalizeUrl(request == null ? null : request.apiBaseUrl());
    String requestApiKey = trimToNull(request == null ? null : request.apiKey());
    Boolean requestUseFullUrl = request == null ? null : request.useFullUrl();
    AiModelConfigRepository.AiModelConfigRecord existing = null;
    if (request != null && request.configId() != null) {
      long configId = parseConfigId(request.configId());
      // 编辑非启用配置时只能取该配置；错误 ID 不得回退到启用配置，避免跨配置使用凭据。
      existing = repository.findById(configId)
          .orElseThrow(() -> new ApiException(
              HttpStatus.NOT_FOUND,
              "AI_MODEL_CONFIG_NOT_FOUND",
              "model config not found"));
    } else if (requestBaseUrl != null && requestApiKey != null) {
      return new ModelConnection(requestBaseUrl, requestUseFullUrl != null && requestUseFullUrl, requestApiKey);
    } else if (requestApiKey != null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "AI_MODEL_CONFIG_REQUIRED",
          "请同时填写 API 请求地址和 API Key");
    }

    if (existing == null) {
      // 保留旧单配置调用，但下面仍验证完整端点，不能用覆盖地址取走启用配置的密钥。
      existing = repository.findActive()
          .orElseThrow(() -> new ApiException(
              HttpStatus.BAD_REQUEST,
              "AI_MODEL_CONFIG_REQUIRED",
              "api base url and api key are required"));
    }
    String baseUrl = requestBaseUrl == null ? normalizeUrl(existing.apiBaseUrl()) : requestBaseUrl;
    boolean useFullUrl = requestUseFullUrl == null ? existing.useFullUrl() : requestUseFullUrl;
    String apiKey = requestApiKey;
    if (apiKey == null) {
      requireUnchangedKeyEndpoint(existing, baseUrl, useFullUrl);
      if (existing.encryptedApiKey() == null || existing.encryptedApiKey().isBlank()) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "AI_MODEL_API_KEY_REQUIRED", "请填写 API Key");
      }
      apiKey = crypto.decrypt(existing.encryptedApiKey());
    }
    return new ModelConnection(baseUrl, useFullUrl, apiKey);
  }

  private long parseConfigId(String value) {
    String normalized = trimToNull(value);
    if (normalized != null && normalized.matches("[1-9][0-9]*")) {
      try {
        return Long.parseLong(normalized);
      } catch (NumberFormatException exception) {
        // 超出 long 范围也属于无效配置 ID，不将原始输入带入错误响应。
      }
    }
    throw new ApiException(
        HttpStatus.BAD_REQUEST,
        "INVALID_AI_MODEL_CONFIG_ID",
        "模型配置 ID 必须为正整数");
  }

  private void requireUnchangedKeyEndpoint(
      AiModelConfigRepository.AiModelConfigRecord existing,
      String apiBaseUrl,
      boolean useFullUrl) {
    // 已保存密钥仅属于该配置的完整原端点；即使只改路径或请求模式，也必须显式重填密钥。
    if (!Objects.equals(normalizeUrl(existing.apiBaseUrl()), normalizeUrl(apiBaseUrl))
        || existing.useFullUrl() != useFullUrl) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "AI_MODEL_API_KEY_REQUIRED",
          "修改 API 请求地址或完整 URL 模式后，请重新填写 API Key");
    }
  }

  private RestClient buildProviderClient(String apiKey) {
    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(Duration.ofSeconds(10));
    requestFactory.setReadTimeout(Duration.ofSeconds(60));
    return RestClient.builder()
        .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
        .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey)
        .requestFactory(requestFactory)
        .build();
  }

  private String buildModelsUrl(String apiBaseUrl, boolean useFullUrl) {
    if (useFullUrl) {
      int responsesIndex = apiBaseUrl.lastIndexOf("/responses");
      if (responsesIndex > 0) {
        return apiBaseUrl.substring(0, responsesIndex) + "/models";
      }
      return apiBaseUrl.endsWith("/models") ? apiBaseUrl : trimTrailingSlash(apiBaseUrl) + "/models";
    }
    return trimTrailingSlash(apiBaseUrl) + "/models";
  }

  private List<String> parseModelIds(JsonNode response) {
    JsonNode data = response == null ? null : response.path("data");
    List<String> modelIds = new ArrayList<>();
    if (data != null && data.isArray()) {
      for (JsonNode item : data) {
        String id = item.path("id").asText("");
        if (!id.isBlank()) {
          modelIds.add(id);
        }
      }
    }
    return modelIds;
  }

  private ValidConfig validateConfig(AiModelConfigRequest request) {
    if (request == null) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_MODEL_CONFIG", "model config request is required");
    }
    String providerName = trimToNull(request.providerName());
    String apiBaseUrl = normalizeUrl(request.apiBaseUrl());
    String modelName = trimToNull(request.modelName());
    String reasoningEffort = normalizeReasoningEffort(request.reasoningEffort());
    String wireApi = normalizeWireApi(request.wireApi());
    int workerConcurrency = normalizeWorkerConcurrency(request.workerConcurrency());
    if (providerName == null || apiBaseUrl == null || modelName == null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_MODEL_CONFIG",
          "providerName, apiBaseUrl and modelName are required");
    }
    return new ValidConfig(
        truncate(providerName, 128),
        truncate(trimToNull(request.notes()), 512),
        truncate(trimToNull(request.licenseUrl()), 512),
        apiBaseUrl,
        request.useFullUrl() != null && request.useFullUrl(),
        truncate(modelName, 128),
        reasoningEffort,
        wireApi,
        workerConcurrency,
        trimToNull(request.apiKey()));
  }

  private String normalizeUrl(String value) {
    String trimmed = trimToNull(value);
    if (trimmed == null) {
      return null;
    }
    if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_MODEL_URL", "api base url must start with http:// or https://");
    }
    return trimTrailingSlash(trimmed);
  }

  private String normalizeReasoningEffort(String value) {
    String normalized = value == null || value.isBlank() ? "high" : value.trim().toLowerCase(Locale.ROOT);
    if (!SUPPORTED_REASONING_EFFORTS.contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_MODEL_REASONING_EFFORT",
          "unsupported reasoning effort");
    }
    return normalized;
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

  private String normalizeWireApi(String value) {
    String normalized = value == null || value.isBlank() ? "responses" : value.trim().toLowerCase(Locale.ROOT);
    if (!"responses".equals(normalized)) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_MODEL_WIRE_API", "only responses wire api is supported");
    }
    return normalized;
  }

  private int normalizeWorkerConcurrency(Integer value) {
    int normalized = value == null ? 3 : value;
    if (normalized < 1 || normalized > 10) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_MODEL_WORKER_CONCURRENCY",
          "worker concurrency must be between 1 and 10");
    }
    return normalized;
  }

  private AuthenticatedUser requireModelManager(Authentication authentication) {
    AuthenticatedUser principal = requirePrincipal(authentication);
    if (principal.roles().contains("system_agent")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "system_agent cannot manage model config");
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

  private AiModelConfigResponse toResponse(AiModelConfigRepository.AiModelConfigRecord record) {
    return new AiModelConfigResponse(
        Long.toString(record.id()),
        record.providerName(),
        record.notes(),
        record.licenseUrl(),
        record.apiBaseUrl(),
        record.useFullUrl(),
        record.modelName(),
        normalizeReasoningEffortForRead(record.reasoningEffort()),
        record.wireApi(),
        record.workerConcurrency(),
        record.apiKeyMask(),
        record.status(),
        formatDateTime(record.updatedAt()),
        record.updatedByName());
  }

  private String maskApiKey(String apiKey) {
    if (apiKey == null || apiKey.isBlank()) {
      return "";
    }
    String trimmed = apiKey.trim();
    if (trimmed.length() <= 8) {
      return "****" + trimmed.substring(Math.max(0, trimmed.length() - 4));
    }
    return trimmed.substring(0, Math.min(6, trimmed.length())) + "..." + trimmed.substring(trimmed.length() - 4);
  }

  private String trimToNull(String value) {
    if (value == null) {
      return null;
    }
    String trimmed = value.trim();
    return trimmed.isBlank() ? null : trimmed;
  }

  private String trimTrailingSlash(String value) {
    if (value == null) {
      return null;
    }
    String result = value.trim();
    while (result.endsWith("/") && result.length() > "https://".length()) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }

  private String truncate(String value, int maxLength) {
    if (value == null || value.length() <= maxLength) {
      return value;
    }
    return value.substring(0, maxLength);
  }

  private String formatDateTime(LocalDateTime dateTime) {
    return dateTime == null ? "" : DATE_TIME.format(dateTime);
  }

  private record ValidConfig(
      String providerName,
      String notes,
      String licenseUrl,
      String apiBaseUrl,
      boolean useFullUrl,
      String modelName,
      String reasoningEffort,
      String wireApi,
      int workerConcurrency,
      String apiKey) {}

  private record ModelConnection(String apiBaseUrl, boolean useFullUrl, String apiKey) {}
}
