package com.labelhub.agent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.web.client.RestClient;

/**
 * 使用 JDK 内置 HttpServer 做本地回环，避免为了断言错误码而引入额外 mock 框架。
 */
class ResponsesModelClientTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final AtomicReference<String> lastAuthorization = new AtomicReference<>();
  private final AtomicReference<String> lastBody = new AtomicReference<>();
  private HttpServer server;

  @BeforeEach
  void startServer() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.start();
  }

  @AfterEach
  void stopServer() {
    if (server != null) {
      server.stop(0);
    }
  }

  @Test
  void resolveUrlAppendsResponsesPath() {
    ResponsesModelClient client = newClient();

    assertThat(client.resolveUrl(config("https://model.test/v1", false))).isEqualTo("https://model.test/v1/responses");
    assertThat(client.resolveUrl(config("https://model.test/v1/", false)))
        .isEqualTo("https://model.test/v1/responses");
    assertThat(client.resolveUrl(config("https://model.test/custom", true))).isEqualTo("https://model.test/custom");
  }

  @Test
  void buildBodyCarriesModelInstructionsAndSchema() throws Exception {
    ResponsesModelClient client = newClient();
    JsonNode schema = MAPPER.readTree("{\"type\":\"object\"}");
    AgentTurnRequest request = new AgentTurnRequest(
        config("https://model.test/v1", false), "系统提示", "用户提示", schema, true, "review_result", 1);

    ObjectNode body = client.buildBody(request);

    assertThat(body.path("model").asText()).isEqualTo("gpt-5.5");
    assertThat(body.path("reasoning").path("effort").asText()).isEqualTo("high");
    assertThat(body.path("instructions").asText()).isEqualTo("系统提示");
    assertThat(body.path("input").asText()).isEqualTo("用户提示");
    assertThat(body.path("text").path("format").path("type").asText()).isEqualTo("json_schema");
    assertThat(body.path("text").path("format").path("name").asText()).isEqualTo("review_result");
    assertThat(body.path("text").path("format").path("strict").asBoolean()).isTrue();
    assertThat(body.path("text").path("format").path("schema")).isEqualTo(schema);
  }

  @Test
  void buildBodyOmitsOptionalFields() {
    ResponsesModelClient client = newClient();
    AgentTurnRequest request = AgentTurnRequest.singleTurn(
        new ModelConfig("https://model.test/v1", false, "sk-test", "gpt-5.5", null, "responses", 1000L),
        "用户提示",
        null,
        "review_result");

    ObjectNode body = client.buildBody(request);

    assertThat(body.has("instructions")).isFalse();
    assertThat(body.has("reasoning")).isFalse();
    assertThat(body.has("text")).isFalse();
  }

  @Test
  void returnsParsedResponseOnSuccess() {
    stub(200, "{\"output_text\":\"{\\\"decision\\\":\\\"PASS\\\"}\",\"usage\":{\"total_tokens\":9}}");
    ResponsesModelClient client = newClient();

    JsonNode response = client.complete(AgentTurnRequest.singleTurn(
        config(localBaseUrl(), false), "用户提示", null, "review_result"));

    assertThat(response.path("output_text").asText()).isEqualTo("{\"decision\":\"PASS\"}");
    assertThat(lastAuthorization.get()).isEqualTo("Bearer sk-test");
    assertThat(lastBody.get()).contains("\"model\":\"gpt-5.5\"").contains("用户提示");
    assertThat(lastBody.get()).doesNotContain("sk-test");
  }

  @Test
  void mapsUnauthorizedToAuthFailed() {
    stub(401, "{\"error\":\"invalid api key\"}");

    assertThatThrownBy(() -> callLocal())
        .isInstanceOf(AgentRuntimeException.class)
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.AUTH_FAILED);
  }

  @Test
  void mapsTooManyRequestsToRateLimited() {
    stub(429, "{\"error\":\"slow down\"}");

    assertThatThrownBy(() -> callLocal())
        .isInstanceOf(AgentRuntimeException.class)
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.RATE_LIMITED);
  }

  @Test
  void mapsServerErrorToModelHttpError() {
    stub(500, "{\"error\":\"upstream broke\"}");

    assertThatThrownBy(() -> callLocal())
        .isInstanceOf(AgentRuntimeException.class)
        .hasMessageContaining("500")
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.MODEL_HTTP_ERROR);
  }

  @ParameterizedTest
  @CsvSource({
      "400,false", "401,false", "403,false", "404,false",
      "408,true", "409,true", "429,true", "500,true", "503,true"
  })
  void classifiesRetryabilityByHttpStatus(int status, boolean retryable) {
    stub(status, "{\"error\":\"upstream says no\"}");

    assertThatThrownBy(() -> callLocal())
        .isInstanceOfSatisfying(AgentRuntimeException.class, exception ->
            assertThat(exception.retryable()).isEqualTo(retryable));
  }

  @Test
  void mapsConnectionFailureToModelUnavailable() {
    // 连一个刚刚释放的本地端口，任何平台上都必然被拒绝。
    ModelConfig unreachable = config("http://127.0.0.1:" + freePort() + "/v1", false);

    assertThatThrownBy(() -> newClient().complete(
            AgentTurnRequest.singleTurn(unreachable, "用户提示", null, "review_result")))
        .isInstanceOf(AgentRuntimeException.class)
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.MODEL_UNAVAILABLE);
  }

  /** 由内核分配再立即释放一个端口，避免写死端口号在别的机器上恰好被占用。 */
  private static int freePort() {
    try (ServerSocket socket = new ServerSocket(0)) {
      return socket.getLocalPort();
    } catch (IOException exception) {
      throw new IllegalStateException("Failed to allocate a free local port", exception);
    }
  }

  private void callLocal() {
    newClient().complete(AgentTurnRequest.singleTurn(config(localBaseUrl(), false), "用户提示", null, "review_result"));
  }

  private String localBaseUrl() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
  }

  private ResponsesModelClient newClient() {
    return new ResponsesModelClient(RestClient.builder(), MAPPER);
  }

  private ModelConfig config(String baseUrl, boolean useFullUrl) {
    return new ModelConfig(baseUrl, useFullUrl, "sk-test", "gpt-5.5", "high", "responses", 5000L);
  }

  private void stub(int status, String body) {
    server.createContext("/v1/responses", exchange -> {
      lastAuthorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
      lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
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
}
