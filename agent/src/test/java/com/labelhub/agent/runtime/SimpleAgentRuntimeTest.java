package com.labelhub.agent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class SimpleAgentRuntimeTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  private static ModelConfig validConfig() {
    return new ModelConfig("https://model.test/v1", false, "sk-test", "gpt-5.5", "high", "responses", 30_000L);
  }

  private static AgentTurnRequest request(ModelConfig config) {
    return AgentTurnRequest.singleTurn(config, "审核这道题", null, "labelhub_ai_review_result");
  }

  private static SimpleAgentRuntime runtimeReturning(JsonNode response) {
    return new SimpleAgentRuntime(request -> response, MAPPER);
  }

  @Test
  void extractsTextUsageAndTurnCount() throws Exception {
    JsonNode response = MAPPER.readTree("""
        {
          "output_text": "{\\"decision\\":\\"PASS\\"}",
          "usage": {"input_tokens": 11, "output_tokens": 7, "total_tokens": 18}
        }
        """);
    AgentTurnResult result = runtimeReturning(response).runTurn(request(validConfig()));

    assertThat(result.text()).isEqualTo("{\"decision\":\"PASS\"}");
    assertThat(result.rawResponse()).isSameAs(response);
    assertThat(result.usage()).isEqualTo(new AgentUsage(11, 7, 18));
    assertThat(result.turns()).isEqualTo(1);
    assertThat(result.latencyMs()).isNotNegative();
  }

  @Test
  void prefersMessageOutputOverReasoning() throws Exception {
    JsonNode response = MAPPER.readTree("""
        {
          "output": [
            {"type": "reasoning", "content": [{"type": "text", "text": "思考过程"}]},
            {"type": "message", "content": [{"type": "output_text", "text": "最终结果"}]}
          ]
        }
        """);
    AgentTurnResult result = runtimeReturning(response).runTurn(request(validConfig()));

    assertThat(result.text()).isEqualTo("最终结果");
    assertThat(result.usage()).isEqualTo(AgentUsage.empty());
  }

  @Test
  void rejectsMissingApiKey() {
    ModelConfig config = new ModelConfig("https://model.test/v1", false, "", "gpt-5.5", "high", "responses", 1000L);

    assertThatThrownBy(() -> runtimeReturning(MAPPER.createObjectNode()).runTurn(request(config)))
        .isInstanceOf(AgentRuntimeException.class)
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.CONFIG_INVALID);
  }

  @Test
  void rejectsUnsupportedWireApi() {
    ModelConfig config = new ModelConfig("https://model.test/v1", false, "sk-test", "gpt-5.5", "high", "chat", 1000L);

    assertThatThrownBy(() -> runtimeReturning(MAPPER.createObjectNode()).runTurn(request(config)))
        .isInstanceOf(AgentRuntimeException.class)
        .hasMessageContaining("Unsupported wire api");
  }

  @Test
  void rejectsMultiTurnRequest() {
    AgentTurnRequest multiTurn = new AgentTurnRequest(
        validConfig(), null, "审核这道题", null, false, "schema", 3);

    assertThatThrownBy(() -> runtimeReturning(MAPPER.createObjectNode()).runTurn(multiTurn))
        .isInstanceOf(AgentRuntimeException.class)
        .hasMessageContaining("single turn");
  }

  @Test
  void propagatesRuntimeErrorCodes() {
    SimpleAgentRuntime runtime = new SimpleAgentRuntime(
        failingWith(new AgentRuntimeException(AgentRuntimeException.RATE_LIMITED, "Model API rate limited")), MAPPER);

    assertThatThrownBy(() -> runtime.runTurn(request(validConfig())))
        .isInstanceOf(AgentRuntimeException.class)
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.RATE_LIMITED);
  }

  @Test
  void wrapsUnexpectedFailures() {
    SimpleAgentRuntime runtime = new SimpleAgentRuntime(failingWith(new IllegalStateException("boom")), MAPPER);

    assertThatThrownBy(() -> runtime.runTurn(request(validConfig())))
        .isInstanceOf(AgentRuntimeException.class)
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.CALL_FAILED);
  }

  @Test
  void failsWhenResponseHasNoText() {
    SimpleAgentRuntime runtime = runtimeReturning(MAPPER.createObjectNode());

    assertThatThrownBy(() -> runtime.runTurn(request(validConfig())))
        .isInstanceOf(AgentRuntimeException.class)
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.EMPTY_OUTPUT);
  }

  private static ModelClient failingWith(RuntimeException exception) {
    return request -> {
      throw exception;
    };
  }
}
