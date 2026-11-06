package com.labelhub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 最小可用的 Agent Runtime：校验请求 → 调一次模型 → 归一化输出。
 *
 * <p>不做多轮编排、不做工具调用，也不持有会话状态；这些能力后续以装饰器方式叠加，不影响现有调用方。
 */
@Component
public class SimpleAgentRuntime implements AgentRuntime {

  private static final Logger log = LoggerFactory.getLogger(SimpleAgentRuntime.class);
  /** 最小版本只支持单轮执行。 */
  private static final int MAX_SUPPORTED_TURNS = 1;
  private static final String SUPPORTED_WIRE_API = "responses";

  private final ModelClient modelClient;
  private final ObjectMapper objectMapper;

  public SimpleAgentRuntime(ModelClient modelClient, ObjectMapper objectMapper) {
    this.modelClient = modelClient;
    this.objectMapper = objectMapper;
  }

  @Override
  public AgentTurnResult runTurn(AgentTurnRequest request) {
    validate(request);
    Instant start = Instant.now();
    JsonNode rawResponse;
    try {
      rawResponse = modelClient.complete(request);
    } catch (AgentRuntimeException exception) {
      throw exception;
    } catch (RuntimeException exception) {
      throw new AgentRuntimeException(
          AgentRuntimeException.CALL_FAILED, "Model call failed: " + exception.getClass().getSimpleName(),
          exception);
    }
    long latencyMs = Duration.between(start, Instant.now()).toMillis();
    JsonNode response = rawResponse == null ? objectMapper.createObjectNode() : rawResponse;
    String text = ModelOutputText.extract(response);
    if (text == null) {
      log.warn("Model response has no text output: model={} latencyMs={}", request.model().model(), latencyMs);
      throw new AgentRuntimeException(AgentRuntimeException.EMPTY_OUTPUT, "Model response has no text output");
    }
    return new AgentTurnResult(text, response, extractUsage(response), latencyMs, MAX_SUPPORTED_TURNS);
  }

  private void validate(AgentTurnRequest request) {
    if (request == null) {
      throw new AgentRuntimeException(AgentRuntimeException.CONFIG_INVALID, "Turn request is required");
    }
    ModelConfig model = request.model();
    if (model == null) {
      throw new AgentRuntimeException(AgentRuntimeException.CONFIG_INVALID, "Model config is required");
    }
    if (isBlank(model.baseUrl())) {
      throw new AgentRuntimeException(AgentRuntimeException.CONFIG_INVALID, "Model base url is required");
    }
    if (isBlank(model.apiKey())) {
      throw new AgentRuntimeException(AgentRuntimeException.CONFIG_INVALID, "Model api key is required");
    }
    if (isBlank(model.model())) {
      throw new AgentRuntimeException(AgentRuntimeException.CONFIG_INVALID, "Model name is required");
    }
    if (!SUPPORTED_WIRE_API.equalsIgnoreCase(model.wireApi())) {
      throw new AgentRuntimeException(
          AgentRuntimeException.CONFIG_INVALID,
          "Unsupported wire api: only " + SUPPORTED_WIRE_API + " is supported");
    }
    if (model.timeoutMs() <= 0) {
      throw new AgentRuntimeException(AgentRuntimeException.CONFIG_INVALID, "Model timeout must be positive");
    }
    if (request.maxTurns() != MAX_SUPPORTED_TURNS) {
      throw new AgentRuntimeException(
          AgentRuntimeException.CONFIG_INVALID, "Only single turn execution is supported");
    }
    if (isBlank(request.userPrompt())) {
      throw new AgentRuntimeException(AgentRuntimeException.CONFIG_INVALID, "User prompt is required");
    }
  }

  private AgentUsage extractUsage(JsonNode response) {
    JsonNode usage = response.path("usage");
    if (usage.isMissingNode() || usage.isNull() || !usage.isObject()) {
      return AgentUsage.empty();
    }
    return new AgentUsage(
        intValue(usage, "input_tokens"), intValue(usage, "output_tokens"), intValue(usage, "total_tokens"));
  }

  private Integer intValue(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value != null && value.isNumber() ? value.asInt() : null;
  }

  private boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
