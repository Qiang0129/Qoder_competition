package com.labelhub.agent.parser;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.model.AiReviewLlmResult;
import java.util.Iterator;
import org.springframework.stereotype.Component;

@Component
public class AiReviewOutputParser {

  private final ObjectMapper objectMapper;

  public AiReviewOutputParser(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  public AiReviewLlmResult parse(JsonNode responseJson, long latencyMs, String modelName) {
    JsonNode result = parseOutputJson(responseJson);
    return new AiReviewLlmResult(
        objectOrEmpty(result.path("scores")),
        result.path("totalScore").isNumber() ? result.path("totalScore").asDouble() : null,
        text(result, "decision"),
        text(result, "comment"),
        arrayOrEmpty(result.path("riskFlags")),
        arrayOrEmpty(result.path("evidence")),
        responseJson,
        modelName,
        Math.toIntExact(Math.min(latencyMs, Integer.MAX_VALUE)));
  }

  private JsonNode parseOutputJson(JsonNode responseJson) {
    String outputText = text(responseJson, "output_text");
    if (outputText == null || outputText.isBlank()) {
      outputText = findMessageOutputText(responseJson.path("output"));
    }
    if (outputText == null || outputText.isBlank()) {
      outputText = findFirstText(responseJson);
    }
    if (outputText == null || outputText.isBlank()) {
      throw new IllegalStateException("LLM response does not contain output text");
    }
    try {
      return objectMapper.readTree(outputText);
    } catch (JsonProcessingException exception) {
      throw new IllegalStateException("LLM response text is not valid JSON", exception);
    }
  }

  /**
   * Responses API 的 output 数组中，reasoning 项的 content[].text 是模型思考过程，
   * 真正结果在 message 项的 output_text 中。必须按 type 精确取，否则拿到的是思考文本。
   */
  private String findMessageOutputText(JsonNode output) {
    if (output == null || !output.isArray()) {
      return null;
    }
    // 从后往前取最后一条 message：部分兼容实现会返回多条 message，
    // 最终答案通常在最后；同一 message 的多个文本分片按顺序拼接。
    for (int index = output.size() - 1; index >= 0; index--) {
      JsonNode item = output.get(index);
      if (!"message".equals(text(item, "type"))) {
        continue;
      }
      JsonNode content = item.get("content");
      if (content == null || !content.isArray()) {
        continue;
      }
      StringBuilder joined = new StringBuilder();
      for (JsonNode part : content) {
        String partType = text(part, "type");
        if (!"output_text".equals(partType) && !"text".equals(partType)) {
          continue;
        }
        String value = text(part, "text");
        if (value != null && !value.isBlank()) {
          joined.append(value);
        }
      }
      if (joined.length() > 0) {
        return joined.toString();
      }
    }
    return null;
  }

  private String findFirstText(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (node.isObject()) {
      if ("reasoning".equals(text(node, "type"))) {
        return null;
      }
      JsonNode text = node.get("text");
      if (text != null && text.isTextual() && !text.asText().isBlank()) {
        return text.asText();
      }
      Iterator<JsonNode> values = node.elements();
      while (values.hasNext()) {
        String found = findFirstText(values.next());
        if (found != null && !found.isBlank()) {
          return found;
        }
      }
    }
    if (node.isArray()) {
      for (JsonNode child : node) {
        String found = findFirstText(child);
        if (found != null && !found.isBlank()) {
          return found;
        }
      }
    }
    return null;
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
