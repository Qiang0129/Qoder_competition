package com.labelhub.agent.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.labelhub.agent.config.AgentProperties;
import com.labelhub.agent.model.AiReviewModelRoutingRuntimeResponse;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.RestClient;

/** 新路由端点的 HTTP 错误语义：404 才表示旧后端，401 重登一次，403/5xx 必须抛出。 */
class BackendClientTest {

  private static final String LOGIN_BODY =
      "{\"accessToken\":\"tok\",\"tokenType\":\"Bearer\",\"expiresIn\":3600,\"user\":{}}";

  private HttpServer server;
  private AgentProperties properties;

  @BeforeEach
  void start() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
    properties = new AgentProperties();
    properties.getBackend().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
  }

  @AfterEach
  void stop() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void routingEndpoint404MeansOldBackend() {
    stubLogin();
    stubRuntime(List.of(404), List.of("{\"error\":\"not found\"}"));

    assertThat(client().getModelRoutingRuntimeConfig()).isNull();
  }

  @Test
  void routingEndpoint403IsNotDegradedToLegacy() {
    stubLogin();
    stubRuntime(List.of(403), List.of("{}"));

    assertThatThrownBy(() -> client().getModelRoutingRuntimeConfig())
        .isInstanceOf(HttpClientErrorException.class);
  }

  @Test
  void routingEndpoint5xxIsThrown() {
    stubLogin();
    stubRuntime(List.of(500), List.of("{}"));

    assertThatThrownBy(() -> client().getModelRoutingRuntimeConfig())
        .isInstanceOf(HttpServerErrorException.class);
  }

  @Test
  void routingEndpoint401ReloginsOnceThen404MeansOldBackend() {
    stubLogin();
    stubRuntime(List.of(401, 404), List.of("{}", "{}"));

    assertThat(client().getModelRoutingRuntimeConfig()).isNull();
  }

  @Test
  void routingEndpoint401ReloginThen403IsThrown() {
    stubLogin();
    stubRuntime(List.of(401, 403), List.of("{}", "{}"));

    assertThatThrownBy(() -> client().getModelRoutingRuntimeConfig())
        .isInstanceOf(HttpClientErrorException.class);
  }

  @Test
  void routingEndpointParsesResponseAndRedactsSecrets() {
    stubLogin();
    stubRuntime(List.of(200), List.of(runtimeJson(
        "c1", "https://user:pass@primary.test/v1?api_key=leak#frag", false, "primary-model",
        "high", "responses", 2, "sk-primary",
        null,
        false, false)));

    AiReviewModelRoutingRuntimeResponse response = client().getModelRoutingRuntimeConfig();

    assertThat(response.primary().configId()).isEqualTo("c1");
    assertThat(response.primary().modelName()).isEqualTo("primary-model");
    assertThat(response.primary().apiKey()).isEqualTo("sk-primary");
    assertThat(response.fallback()).isNull();
    assertThat(response.policy().policyVersion()).isEqualTo("route-policy-v1");
    assertThat(response.policy().revision()).isEqualTo(3);
    // 含密钥的 DTO toString 不得回显密钥或可能携带 query 凭据的原始端点。
    assertThat(response.toString())
        .doesNotContain("sk-primary", "api_key", "leak", "#frag", "user:pass");
  }

  private BackendClient client() {
    return new BackendClient(RestClient.builder(), properties);
  }

  private void stubLogin() {
    server.createContext("/api/auth/login", exchange -> respond(exchange, HttpStatus.OK.value(),
        LOGIN_BODY));
  }

  private void stubRuntime(List<Integer> statuses, List<String> bodies) {
    AtomicInteger index = new AtomicInteger();
    server.createContext("/api/ai-review/model-routing/runtime", exchange -> {
      int i = index.getAndIncrement();
      int status = i < statuses.size() ? statuses.get(i) : statuses.get(statuses.size() - 1);
      String body = i < bodies.size() ? bodies.get(i) : bodies.get(bodies.size() - 1);
      respond(exchange, status, body);
    });
  }

  private void respond(HttpExchange exchange, int status, String body) throws IOException {
    byte[] payload = body.getBytes(StandardCharsets.UTF_8);
    exchange.getResponseHeaders().add("Content-Type", "application/json");
    exchange.sendResponseHeaders(status, payload.length);
    try (OutputStream out = exchange.getResponseBody()) {
      out.write(payload);
    }
  }

  private static String runtimeJson(
      String configId, String apiBaseUrl, boolean useFullUrl, String modelName,
      String reasoningEffort, String wireApi, int workerConcurrency, String apiKey,
      String fallbackConfigId, boolean fallbackOnFailure, boolean verifyWithFallback) {
    String fallback = fallbackConfigId == null ? "null" : """
        {"configId":"%s","apiBaseUrl":"https://fallback.test/v1","useFullUrl":false,
         "modelName":"fallback-model","reasoningEffort":"high","wireApi":"responses",
         "workerConcurrency":2,"apiKey":"sk-fallback"}
        """.formatted(fallbackConfigId);
    return """
        {"primary":{"configId":"%s","apiBaseUrl":"%s","useFullUrl":%s,"modelName":"%s",
         "reasoningEffort":"%s","wireApi":"%s","workerConcurrency":%d,"apiKey":"%s"},
         "fallback":%s,
         "policy":{"policyVersion":"route-policy-v1","revision":3,
         "fallbackOnFailure":%s,"verifyWithFallback":%s}}
        """.formatted(configId, apiBaseUrl, useFullUrl, modelName, reasoningEffort, wireApi,
            workerConcurrency, apiKey, fallback, fallbackOnFailure, verifyWithFallback);
  }
}
