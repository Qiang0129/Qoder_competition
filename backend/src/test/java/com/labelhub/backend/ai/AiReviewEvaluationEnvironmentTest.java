package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AiReviewEvaluationEnvironmentTest {

  @Mock
  private AiReviewModelRoutingService routingService;

  private final ObjectMapper objectMapper = new ObjectMapper();
  private AiReviewEvaluationEnvironment environment;

  @BeforeEach
  void setUp() {
    environment = new AiReviewEvaluationEnvironment(routingService, objectMapper);
  }

  @Test
  void captureIncludesRevisionAndSafePrimaryFallbackWithoutKeyOrTimeout() {
    when(routingService.environment()).thenReturn(routingEnvironment());

    JsonNode captured = environment.capture();

    JsonNode primary = captured.path("primary");
    assertThat(primary.path("configId").asText()).isEqualTo("1");
    assertThat(primary.path("endpoint").asText()).isEqualTo("https://example.invalid/v1");
    assertThat(primary.path("useFullUrl").asBoolean()).isFalse();
    assertThat(primary.path("model").asText()).isEqualTo("claude-fable-5-1");
    assertThat(primary.path("reasoningEffort").asText()).isEqualTo("high");
    assertThat(primary.path("wireApi").asText()).isEqualTo("responses");
    assertThat(primary.has("timeoutMs")).isFalse();
    assertThat(primary.has("apiKey")).isFalse();

    JsonNode routing = captured.path("routing");
    assertThat(routing.path("policyVersion").asText()).isEqualTo("route-policy-v1");
    assertThat(routing.path("revision").asInt()).isEqualTo(7);
    assertThat(routing.path("fallbackOnFailure").asBoolean()).isTrue();
    assertThat(routing.path("verifyWithFallback").asBoolean()).isTrue();
    assertThat(routing.path("primary").path("configId").asText()).isEqualTo("1");
    assertThat(routing.path("fallback").path("configId").asText()).isEqualTo("2");
    assertThat(routing.path("fallback").path("model").asText()).isEqualTo("claude-haiku-5-5");
    assertThat(routing.path("primary").has("timeoutMs")).isFalse();
    assertThat(routing.path("primary").has("apiKey")).isFalse();
    assertThat(routing.path("fallback").has("timeoutMs")).isFalse();
    assertThat(routing.path("fallback").has("apiKey")).isFalse();
  }

  @Test
  void captureKeepsPolicyVersionsAndPrimaryMatchesRoutingPrimary() {
    when(routingService.environment()).thenReturn(routingEnvironment());

    JsonNode captured = environment.capture();

    assertThat(captured.path("primary")).isEqualTo(captured.path("routing").path("primary"));
    assertThat(captured.path("scoringPolicyVersion").asText()).isEqualTo("weighted-score-v1");
    assertThat(captured.path("verificationPolicyVersion").asText()).isEqualTo("evidence-verification-v1");
    assertThat(captured.path("retrievalVersion").asText()).isEqualTo("lexical-few-shot-v1");
  }

  @Test
  void captureKeepsFallbackNullWhenRoutingDisabled() {
    when(routingService.environment()).thenReturn(routingEnvironmentDisabled());

    JsonNode captured = environment.capture();

    JsonNode routing = captured.path("routing");
    assertThat(routing.path("fallbackOnFailure").asBoolean()).isFalse();
    assertThat(routing.path("verifyWithFallback").asBoolean()).isFalse();
    assertThat(routing.path("fallback").isNull()).isTrue();
    assertThat(captured.path("primary").path("configId").asText()).isEqualTo("1");
  }

  @Test
  void hashUsesCanonicalRoutingEnvironment() {
    when(routingService.environment()).thenReturn(routingEnvironment());
    String first = environment.hash();
    when(routingService.environment()).thenReturn(routingEnvironment());
    String second = environment.hash();

    assertThat(first).isNotBlank();
    assertThat(first).isEqualTo(second);
  }

  private ObjectNode routingEnvironment() {
    ObjectNode routing = objectMapper.createObjectNode();
    routing.put("policyVersion", "route-policy-v1");
    routing.put("revision", 7);
    routing.put("fallbackOnFailure", true);
    routing.put("verifyWithFallback", true);
    routing.set("primary", safeModel("1", "https://example.invalid/v1", "claude-fable-5-1", "high"));
    routing.set("fallback", safeModel("2", "https://fallback.invalid/v1", "claude-haiku-5-5", "low"));
    return routing;
  }

  private ObjectNode routingEnvironmentDisabled() {
    ObjectNode routing = objectMapper.createObjectNode();
    routing.put("policyVersion", "route-policy-v1");
    routing.put("revision", 3);
    routing.put("fallbackOnFailure", false);
    routing.put("verifyWithFallback", false);
    routing.set("primary", safeModel("1", "https://example.invalid/v1", "claude-fable-5-1", "high"));
    routing.putNull("fallback");
    return routing;
  }

  private ObjectNode safeModel(
      String configId, String endpoint, String model, String reasoningEffort) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("configId", configId);
    node.put("endpoint", endpoint);
    node.put("useFullUrl", false);
    node.put("model", model);
    node.put("reasoningEffort", reasoningEffort);
    node.put("wireApi", "responses");
    return node;
  }
}
