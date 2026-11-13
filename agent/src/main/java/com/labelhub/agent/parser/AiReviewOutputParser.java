package com.labelhub.agent.parser;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.runtime.AgentUsage;
import com.labelhub.agent.runtime.ModelOutputText;
import org.springframework.stereotype.Component;

@Component
public class AiReviewOutputParser {

  private final ObjectMapper objectMapper;

  public AiReviewOutputParser(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  public AiReviewLlmResult parse(
      JsonNode responseJson, long latencyMs, String modelName, AgentUsage usage) {
    JsonNode result = parseOutputJson(responseJson);
    return new AiReviewLlmResult(
        objectOrEmpty(result.path("scores")),
        result.path("totalScore").isNumber() ? result.path("totalScore").asDouble() : null,
        text(result, "decision"),
        text(result, "comment"),
        arrayOrEmpty(result.path("riskFlags")),
        arrayOrEmpty(result.path("evidence")),
        arrayOrEmpty(result.path("fieldIssues")),
        responseJson,
        modelName,
        Math.toIntExact(Math.min(latencyMs, Integer.MAX_VALUE)),
        usage == null ? AgentUsage.empty() : usage);
  }

  private JsonNode parseOutputJson(JsonNode responseJson) {
    // 文本提取逻辑归 runtime 层统一维护，本类只负责把文本解释成预审结果 JSON。
    String outputText = ModelOutputText.extract(responseJson);
    if (outputText == null || outputText.isBlank()) {
      throw new IllegalStateException("LLM response does not contain output text");
    }
    try {
      return objectMapper.readTree(outputText);
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("LLM response text is not valid JSON", exception);
    }
  }

  private JsonNode objectOrEmpty(JsonNode node) {
    return node != null && node.isObject() ? node : objectMapper.createObjectNode();
  }

  private ArrayNode arrayOrEmpty(JsonNode node) {
    return node != null && node.isArray() ? (ArrayNode) node : objectMapper.createArrayNode();
  }

  private String text(JsonNode node, String field) {
    if (node == null || field == null || !node.has(field) || node.get(field).isNull()) {
      return null;
    }
    JsonNode value = node.get(field);
    return value.isTextual() ? value.asText() : value.toString();
  }
}
