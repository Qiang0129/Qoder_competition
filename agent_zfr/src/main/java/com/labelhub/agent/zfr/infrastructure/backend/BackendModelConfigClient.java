package com.labelhub.agent.zfr.infrastructure.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.zfr.assistant.model.ModelRuntimeConfig;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * 以 system_agent 身份读取 backend 的模型运行时配置。
 *
 * 与 agent 模块保持同一套服务登录方式：先用服务登录令牌换取访问令牌，
 * 再访问需要鉴权的接口；访问令牌失效时重新登录一次。
 */
@Component
public class BackendModelConfigClient {

  private static final Logger log = LoggerFactory.getLogger(BackendModelConfigClient.class);
  private static final String SERVICE_LOGIN_TOKEN_HEADER = "X-LabelHub-Service-Login-Token";
  private static final String RUNTIME_CONFIG_PATH = "/api/ai-review/model-config/runtime";

  private final AgentZfrProperties properties;
  private final RestClient restClient;

  private volatile String accessToken;

  public BackendModelConfigClient(AgentZfrProperties properties) {
    this.properties = properties;

    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(Duration.ofSeconds(5));
    requestFactory.setReadTimeout(Duration.ofSeconds(15));

    this.restClient = RestClient.builder()
        .baseUrl(properties.getBackend().getBaseUrl())
        .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
        .requestFactory(requestFactory)
        .build();
  }

  /**
   * 读取 backend 的运行时模型配置；backend 不可用时退回到本地环境变量。
   */
  public ModelRuntimeConfig resolve() {
    try {
      ModelRuntimeConfig config = fetch();
      log.debug("Using backend model config: model={}", config.modelName());
      return config;
    } catch (RuntimeException failure) {
      log.warn("Backend model config unavailable, falling back to local llm settings", failure);
      return fallback();
    }
  }

  private ModelRuntimeConfig fetch() {
    try {
      return requestRuntimeConfig();
    } catch (HttpClientErrorException.Unauthorized unauthorized) {
      accessToken = null;
      ensureToken();
      return requestRuntimeConfig();
    }
  }

  private ModelRuntimeConfig requestRuntimeConfig() {
    ensureToken();

    BackendRuntimeConfig response = restClient.get()
        .uri(RUNTIME_CONFIG_PATH)
        .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
        .retrieve()
        .body(BackendRuntimeConfig.class);

    if (response == null) {
      throw new IllegalStateException("backend returned empty model runtime config");
    }
    if (response.apiBaseUrl() == null || response.apiBaseUrl().isBlank()
        || response.modelName() == null || response.modelName().isBlank()) {
      throw new IllegalStateException("backend model runtime config is incomplete");
    }

    return new ModelRuntimeConfig(
        response.apiBaseUrl(),
        response.useFullUrl(),
        response.apiKey() == null ? "" : response.apiKey(),
        response.modelName(),
        response.reasoningEffort(),
        response.wireApi()
    );
  }

  private ModelRuntimeConfig fallback() {
    AgentZfrProperties.Llm llm = properties.getLlm();

    if (llm.getBaseUrl() == null || llm.getBaseUrl().isBlank()
        || llm.getModel() == null || llm.getModel().isBlank()) {
      throw new IllegalStateException(
          "model config is unavailable: backend call failed and LABELHUB_LLM_* is not configured"
      );
    }

    log.warn("Using local fallback model config: model={}", llm.getModel());

    return new ModelRuntimeConfig(
        llm.getBaseUrl(),
        false,
        llm.getApiKey() == null ? "" : llm.getApiKey(),
        llm.getModel(),
        llm.getReasoningEffort(),
        "chat_completions"
    );
  }

  /**
   * 供其他 backend 内部调用复用的服务访问令牌。
   *
   * 历史检索等内部接口使用同一个 system_agent 身份，避免每个客户端各自登录。
   */
  public String accessToken() {
    ensureToken();
    return accessToken;
  }

  /** 令牌失效时清空，下一次调用重新登录。 */
  public void invalidateAccessToken() {
    accessToken = null;
  }

  private void ensureToken() {
    if (accessToken != null && !accessToken.isBlank()) {
      return;
    }

    synchronized (this) {
      if (accessToken != null && !accessToken.isBlank()) {
        return;
      }

      RestClient.RequestBodySpec loginRequest = restClient.post().uri("/api/auth/login");
      String serviceLoginToken = properties.getBackend().getServiceLoginToken();
      if (serviceLoginToken != null && !serviceLoginToken.isBlank()) {
        loginRequest.header(SERVICE_LOGIN_TOKEN_HEADER, serviceLoginToken);
      }

      LoginResponse response = loginRequest
          .body(Map.of(
              "username", properties.getBackend().getUsername(),
              "password", properties.getBackend().getPassword(),
              "role", properties.getBackend().getRole()))
          .retrieve()
          .body(LoginResponse.class);

      if (response == null || response.accessToken() == null || response.accessToken().isBlank()) {
        throw new IllegalStateException("backend login did not return an access token");
      }

      accessToken = response.accessToken();
      log.info("agent_zfr logged in to backend as {}", properties.getBackend().getUsername());
    }
  }

  private record LoginResponse(String accessToken, String tokenType, long expiresIn, JsonNode user) {}

  private record BackendRuntimeConfig(
      String apiBaseUrl,
      boolean useFullUrl,
      String modelName,
      String reasoningEffort,
      String wireApi,
      int workerConcurrency,
      String apiKey
  ) {}
}
