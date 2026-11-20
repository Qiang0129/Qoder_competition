package com.labelhub.agent.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.config.AgentProperties;
import com.labelhub.agent.model.AiReviewCompleteRequest;
import com.labelhub.agent.model.AiReviewFailRequest;
import com.labelhub.agent.model.AiReviewHeartbeatRequest;
import com.labelhub.agent.model.AiReviewJobClaimRequest;
import com.labelhub.agent.model.AiReviewJobClaimResponse;
import com.labelhub.agent.model.AiModelRuntimeConfig;
import com.labelhub.agent.model.AiReviewModelRoutingRuntimeResponse;
import java.time.Duration;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

@Component
public class BackendClient {

  private static final Logger log = LoggerFactory.getLogger(BackendClient.class);
  private static final String SERVICE_LOGIN_TOKEN_HEADER = "X-LabelHub-Service-Login-Token";

  private final RestClient restClient;
  private final AgentProperties properties;
  private volatile String accessToken;

  public BackendClient(RestClient.Builder builder, AgentProperties properties) {
    this.properties = properties;
    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(Duration.ofSeconds(10));
    requestFactory.setReadTimeout(Duration.ofSeconds(60));
    this.restClient = builder
        .baseUrl(properties.getBackend().getBaseUrl())
        .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
        .requestFactory(requestFactory)
        .build();
  }

  public AiReviewJobClaimResponse claimNext() {
    try {
      // 心跳被配置关掉时不能声明支持心跳，否则后端设了租约却收不到续租，在途任务会被误回收。
      boolean heartbeatEnabled = properties.getWorker().getHeartbeatIntervalMs() > 0;
      return postAuthorized(
          "/api/ai-review/jobs/claim-next",
          new AiReviewJobClaimRequest(heartbeatEnabled, true),
          AiReviewJobClaimResponse.class);
    } catch (HttpClientErrorException exception) {
      if (exception.getStatusCode() == HttpStatus.NOT_FOUND) {
        return null;
      }
      throw exception;
    }
  }

  public void complete(String jobId, AiReviewCompleteRequest request) {
    postAuthorized("/api/ai-review/jobs/" + jobId + "/complete", request, JsonNode.class);
  }

  public void fail(String jobId, String runToken, String errorSummary, Boolean retryable) {
    postAuthorized(
        "/api/ai-review/jobs/" + jobId + "/fail",
        new AiReviewFailRequest(runToken, errorSummary, retryable),
        JsonNode.class);
  }

  /** 续租。任务已被回收时后端返回 409 AI_REVIEW_RUN_STALE，由调用方决定停止心跳。 */
  public void heartbeat(String jobId, String runToken) {
    postAuthorized(
        "/api/ai-review/jobs/" + jobId + "/heartbeat",
        new AiReviewHeartbeatRequest(runToken),
        JsonNode.class);
  }

  public AiModelRuntimeConfig getModelRuntimeConfig() {
    ensureToken();
    try {
      return restClient.get()
          .uri("/api/ai-review/model-config/runtime")
          .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
          .retrieve()
          .body(AiModelRuntimeConfig.class);
    } catch (HttpClientErrorException.Unauthorized exception) {
      accessToken = null;
      ensureToken();
      return restClient.get()
          .uri("/api/ai-review/model-config/runtime")
          .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
          .retrieve()
          .body(AiModelRuntimeConfig.class);
    }
  }

  /**
   * 拉取备用模型路由运行态。仅当旧后端未实现该端点（HTTP 404）时返回 null，由调用方走旧
   * {@code /model-config/runtime} 兼容路径；401 会重登一次再试，重试后仍是非 404 错误必须抛出。
   * 403/5xx 属于真实错误，绝不静默吞掉并伪装成旧后端。
   */
  public AiReviewModelRoutingRuntimeResponse getModelRoutingRuntimeConfig() {
    ensureToken();
    try {
      return getModelRoutingRuntimeConfigOnce();
    } catch (HttpClientErrorException.Unauthorized exception) {
      accessToken = null;
      ensureToken();
      return getModelRoutingRuntimeConfigOnce();
    }
  }

  private AiReviewModelRoutingRuntimeResponse getModelRoutingRuntimeConfigOnce() {
    try {
      return restClient.get()
          .uri("/api/ai-review/model-routing/runtime")
          .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
          .retrieve()
          .body(AiReviewModelRoutingRuntimeResponse.class);
    } catch (HttpClientErrorException exception) {
      if (exception.getStatusCode() == HttpStatus.NOT_FOUND) {
        return null;
      }
      throw exception;
    }
  }

  private <T> T postAuthorized(String path, Object body, Class<T> responseType) {
    ensureToken();
    try {
      return restClient.post()
          .uri(path)
          .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
          .body(body == null ? Map.of() : body)
          .retrieve()
          .body(responseType);
    } catch (HttpClientErrorException.Unauthorized exception) {
      accessToken = null;
      ensureToken();
      return restClient.post()
          .uri(path)
          .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
          .body(body == null ? Map.of() : body)
          .retrieve()
          .body(responseType);
    }
  }

  private void ensureToken() {
    if (accessToken != null && !accessToken.isBlank()) {
      return;
    }
    synchronized (this) {
      if (accessToken != null && !accessToken.isBlank()) {
        return;
      }
      RestClient.RequestBodySpec loginRequest = restClient.post()
          .uri("/api/auth/login");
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
        throw new IllegalStateException("LabelHub backend login did not return an access token");
      }
      accessToken = response.accessToken();
      log.info("LabelHub Agent logged in as {}", properties.getBackend().getUsername());
    }
  }

  private record LoginResponse(String accessToken, String tokenType, long expiresIn, JsonNode user) {}
}
