package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import java.net.SocketTimeoutException;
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

  public AiReviewPreviewClient(
      AiReviewPreviewProperties properties,
      ObjectMapper objectMapper) {
    this.properties = properties;
    this.objectMapper = objectMapper;
    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(Duration.ofMillis(properties.getConnectTimeoutMs()));
    requestFactory.setReadTimeout(Duration.ofMillis(properties.getRequestTimeoutMs()));
    this.restClient = RestClient.builder()
        .baseUrl(properties.getBaseUrl())
        .requestFactory(requestFactory)
        .build();
  }

  public JsonNode preview(JsonNode payload) {
    if (!properties.isEnabled()) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_PREVIEW_DISABLED",
          "ai review preview is disabled");
    }
    try {
      JsonNode response = restClient.post()
          .uri("/internal/ai-review/preview")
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
