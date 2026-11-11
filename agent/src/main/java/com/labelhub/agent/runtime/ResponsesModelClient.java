package com.labelhub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.SocketTimeoutException;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** 基于 OpenAI 兼容 Responses API 的模型客户端。 */
@Component
public class ResponsesModelClient implements ModelClient {

  private static final Logger log = LoggerFactory.getLogger(ResponsesModelClient.class);
  private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);
  /** 上报给后端的错误摘要长度上限，避免把整段响应体写进日志。 */
  private static final int ERROR_BODY_LIMIT = 500;

  private final RestClient.Builder restClientBuilder;
  private final ObjectMapper objectMapper;

  public ResponsesModelClient(RestClient.Builder restClientBuilder, ObjectMapper objectMapper) {
    this.restClientBuilder = restClientBuilder;
    this.objectMapper = objectMapper;
  }

  @Override
  public JsonNode complete(AgentTurnRequest request) {
    ModelConfig model = request.model();
    try {
      return buildClient(model).post()
          .uri(resolveUrl(model))
          .body(buildBody(request))
          .retrieve()
          .body(JsonNode.class);
    } catch (HttpStatusCodeException exception) {
      throw translateHttpError(exception, model);
    } catch (ResourceAccessException exception) {
      throw translateIoError(exception, model);
    }
  }

  /** {@code useFullUrl=true} 时 baseUrl 即完整端点，否则按 Responses API 约定拼接 {@code /responses}。 */
  String resolveUrl(ModelConfig model) {
    if (model.useFullUrl()) {
      return model.baseUrl();
    }
    return trimTrailingSlash(model.baseUrl()) + "/responses";
  }

  ObjectNode buildBody(AgentTurnRequest request) {
    ModelConfig model = request.model();
    ObjectNode root = objectMapper.createObjectNode();
    root.put("model", model.model());
    if (model.reasoningEffort() != null && !model.reasoningEffort().isBlank()) {
      root.putObject("reasoning").put("effort", model.reasoningEffort());
    }
    if (request.systemPrompt() != null && !request.systemPrompt().isBlank()) {
      root.put("instructions", request.systemPrompt());
    }
    root.put("input", request.userPrompt());
    if (request.outputSchema() != null && !request.outputSchema().isNull()) {
      ObjectNode format = root.putObject("text").putObject("format");
      format.put("type", "json_schema");
      format.put("name", request.outputSchemaName());
      format.put("strict", request.strictOutputSchema());
      format.set("schema", request.outputSchema());
    }
    return root;
  }

  private RestClient buildClient(ModelConfig model) {
    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(CONNECT_TIMEOUT);
    requestFactory.setReadTimeout(Duration.ofMillis(model.timeoutMs()));
    // clone 避免把单次调用的鉴权头和超时写回共享 builder。
    return restClientBuilder.clone()
        .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
        .defaultHeader(HttpHeaders.AUTHORIZATION, "Bearer " + model.apiKey())
        .requestFactory(requestFactory)
        .build();
  }

  private AgentRuntimeException translateHttpError(HttpStatusCodeException exception, ModelConfig model) {
    HttpStatus status = HttpStatus.resolve(exception.getStatusCode().value());
    String detail = truncate(exception.getResponseBodyAsString());
    if (status == HttpStatus.UNAUTHORIZED || status == HttpStatus.FORBIDDEN) {
      log.warn("Model API auth failed: model={} status={}", model.model(), exception.getStatusCode().value());
      return new AgentRuntimeException(
          AgentRuntimeException.AUTH_FAILED,
          "Model API auth failed with status " + exception.getStatusCode().value(),
          exception);
    }
    if (status == HttpStatus.TOO_MANY_REQUESTS) {
      log.warn("Model API rate limited: model={}", model.model());
      return new AgentRuntimeException(
          AgentRuntimeException.RATE_LIMITED, "Model API rate limited", exception);
    }
    log.warn(
        "Model API HTTP error: model={} status={} body={}",
        model.model(),
        exception.getStatusCode().value(),
        detail);
    return new AgentRuntimeException(
        AgentRuntimeException.MODEL_HTTP_ERROR,
        "Model API returned status " + exception.getStatusCode().value()
            + (detail.isEmpty() ? "" : ": " + detail),
        exception,
        isRetryableStatus(exception.getStatusCode().value()));
  }

  /** 4xx 是请求本身有问题，重试只会重复失败；408/409/429 与 5xx 属可恢复的瞬时故障。 */
  private boolean isRetryableStatus(int status) {
    return status == 408 || status == 409 || status == 429 || status >= 500;
  }

  private AgentRuntimeException translateIoError(ResourceAccessException exception, ModelConfig model) {
    if (isTimeout(exception)) {
      log.warn("Model API timeout: model={} timeoutMs={}", model.model(), model.timeoutMs());
      return new AgentRuntimeException(
          AgentRuntimeException.TIMEOUT,
          "Model API call timed out after " + model.timeoutMs() + "ms",
          exception);
    }
    log.warn("Model API unreachable: model={} reason={}", model.model(), exception.getMessage());
    return new AgentRuntimeException(
        AgentRuntimeException.MODEL_UNAVAILABLE,
        "Model API unreachable: " + truncate(exception.getMessage()),
        exception);
  }

  private boolean isTimeout(ResourceAccessException exception) {
    Throwable cause = exception.getCause();
    while (cause != null) {
      if (cause instanceof SocketTimeoutException
          || cause instanceof java.net.http.HttpTimeoutException) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }

  private String truncate(String value) {
    if (value == null) {
      return "";
    }
    String trimmed = value.trim();
    return trimmed.length() <= ERROR_BODY_LIMIT ? trimmed : trimmed.substring(0, ERROR_BODY_LIMIT) + "...";
  }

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
}
