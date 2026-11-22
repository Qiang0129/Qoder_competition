package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;
import java.time.Duration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/** 调用 Agent 内部试运行接口；业务错误统一映射为后端 ApiException。 */
@Component
public class AiReviewPreviewClient {

  private final AiReviewPreviewProperties properties;
  private final ObjectMapper objectMapper;
  private final RestClient restClient;
  private final RestClient optimizationClient;

  public AiReviewPreviewClient(
      AiReviewPreviewProperties properties,
      ObjectMapper objectMapper) {
    this.properties = properties;
    this.objectMapper = objectMapper;
    this.restClient = createClient(Duration.ofMillis(properties.getRequestTimeoutMs()));
    // 一个优化请求包含生成和多次回放，由后台执行，使用独立于试运行的总时限。
    this.optimizationClient = createClient(Duration.ofMinutes(40));
  }

  private RestClient createClient(Duration timeout) {
    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()));
    requestFactory.setReadTimeout(timeout);
    return RestClient.builder()
        .baseUrl(properties.getBaseUrl())
        .requestFactory(requestFactory)
        .build();
  }

  public JsonNode preview(JsonNode payload) {
    return invoke(restClient, "/internal/ai-review/preview", payload);
  }

  /** 逐行消费 Agent 的事件，等到明确的终止结果后才完成本次优化。 */
  public JsonNode optimize(JsonNode payload, Consumer<JsonNode> progress) {
    if (!properties.isEnabled()) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_PREVIEW_DISABLED", "Agent 试运行服务未启用");
    }
    return optimizationClient.post()
        .uri("/internal/ai-review/optimization")
        .header("X-LabelHub-Internal-Token", properties.getInternalToken())
        .contentType(MediaType.APPLICATION_JSON)
        .body(payload)
        .exchange((request, response) -> {
          if (!response.getStatusCode().is2xxSuccessful()) {
            throw new ApiException(HttpStatus.BAD_GATEWAY, "AI_REVIEW_OPTIMIZATION_AGENT_ERROR",
                "Agent 优化接口返回 HTTP " + response.getStatusCode().value());
          }
          try (var reader = new BufferedReader(new InputStreamReader(response.getBody(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
              JsonNode event = objectMapper.readTree(line);
              JsonNode data = event.path("data");
              switch (event.path("type").asText()) {
                case "progress" -> progress.accept(data);
                case "result" -> { return data; }
                case "error" -> throw new ApiException(HttpStatus.BAD_GATEWAY,
                    "AI_REVIEW_OPTIMIZATION_AGENT_ERROR", "Agent 优化失败：" + data.path("code").asText());
                default -> throw new ApiException(HttpStatus.BAD_GATEWAY,
                    "AI_REVIEW_OPTIMIZATION_INVALID_EVENT", "Agent 返回未知优化事件");
              }
            }
          }
          throw new ApiException(HttpStatus.BAD_GATEWAY, "AI_REVIEW_OPTIMIZATION_INCOMPLETE",
              "Agent 连接在返回优化结果前结束");
        });
  }

  private JsonNode invoke(RestClient client, String path, JsonNode payload) {
    if (!properties.isEnabled()) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_PREVIEW_DISABLED",
          "ai review preview is disabled");
    }
    try {
      JsonNode response = client.post()
          .uri(path)
          .header("X-LabelHub-Internal-Token", properties.getInternalToken())
          .contentType(MediaType.APPLICATION_JSON)
          .body(payload)
          .retrieve()
          .body(JsonNode.class);
      return response == null ? objectMapper.createObjectNode() : response;
    } catch (RestClientResponseException exception) {
      String code = readErrorCode(exception.getResponseBodyAsString());
      if ("AGENT_INPUT_TOO_LARGE".equals(code)) {
        throw new ApiException(
            HttpStatus.BAD_REQUEST,
            "AI_PREVIEW_INPUT_TOO_LARGE",
            "prompt exceeds configured limits");
      }
      throw new ApiException(
          HttpStatus.BAD_GATEWAY,
          "AI_PREVIEW_AGENT_ERROR",
          "agent preview failed: " + exception.getStatusText());
    } catch (ResourceAccessException exception) {
      boolean timeout = exception.getCause() instanceof SocketTimeoutException;
      throw new ApiException(
          timeout ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.BAD_GATEWAY,
          timeout ? "AI_PREVIEW_TIMEOUT" : "AI_PREVIEW_AGENT_UNAVAILABLE",
          timeout ? "agent preview timed out" : "agent preview is unavailable");
    }
  }

  private String readErrorCode(String body) {
    if (body == null || body.isBlank()) {
      return "";
    }
    try {
      return objectMapper.readTree(body).path("code").asText("");
    } catch (Exception exception) {
      return "";
    }
  }
}
