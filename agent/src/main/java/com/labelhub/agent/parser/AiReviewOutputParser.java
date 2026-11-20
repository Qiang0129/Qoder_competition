package com.labelhub.agent.parser;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.AgentUsage;
import com.labelhub.agent.runtime.ModelOutputText;
import java.util.ArrayList;
import java.util.List;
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
    return parseOutputText(requireOutputText(responseJson));
  }

  /**
   * 解析模型文本为 JSON 对象（不限于预审结果结构）。
   *
   * <p>供核验等其他严格 JSON 输出复用同样的平衡对象兜底；调用方自行校验业务字段。
   * 输出为空按 {@code AGENT_EMPTY_OUTPUT}、无 JSON 对象按 {@code AGENT_OUTPUT_INVALID} 上抛。
   */
  public JsonNode parseObjectText(JsonNode responseJson) {
    return parseOutputText(requireOutputText(responseJson));
  }

  private String requireOutputText(JsonNode responseJson) {
    String outputText = ModelOutputText.extract(responseJson);
    if (outputText == null || outputText.isBlank()) {
      throw new AgentRuntimeException(
          AgentRuntimeException.EMPTY_OUTPUT,
          "LLM response does not contain output text",
          null,
          true);
    }
    return outputText;
  }

  /**
   * 依次尝试全文、Markdown 围栏内容、第一个平衡的 JSON 对象。
   *
   * <p>兼容网关不保证 json_schema 严格生效，模型偶尔会在 JSON 前后加说明或代码围栏。
   */
  private JsonNode parseOutputText(String outputText) {
    JsonNode direct = tryParseObject(outputText.strip());
    if (direct != null) {
      return direct;
    }

    for (String candidate : fencedCandidates(outputText)) {
      JsonNode parsed = tryParseObject(candidate);
      if (parsed != null) {
        return parsed;
      }
    }

    JsonNode balanced = firstBalancedJsonObject(outputText);
    if (balanced != null) {
      return balanced;
    }

    throw new AgentRuntimeException(
        AgentRuntimeException.OUTPUT_INVALID,
        "LLM response text does not contain a valid JSON object",
        null,
        true);
  }

  private JsonNode tryParseObject(String candidate) {
    if (candidate == null || candidate.isBlank()) {
      return null;
    }
    try {
      JsonNode node = objectMapper.readTree(candidate);
      return node != null && node.isObject() ? node : null;
    } catch (JsonProcessingException exception) {
      return null;
    }
  }

  private List<String> fencedCandidates(String text) {
    List<String> candidates = new ArrayList<>();
    int cursor = 0;

    while (true) {
      int start = text.indexOf("```", cursor);
      if (start < 0) {
        break;
      }
      int contentStart = text.indexOf('\n', start + 3);
      if (contentStart < 0) {
        break;
      }
      int end = text.indexOf("```", contentStart + 1);
      if (end < 0) {
        break;
      }

      String candidate = text.substring(contentStart + 1, end).strip();
      if (!candidate.isBlank()) {
        candidates.add(candidate);
      }
      cursor = end + 3;
    }

    return candidates;
  }

  private JsonNode firstBalancedJsonObject(String text) {
    for (int start = text.indexOf('{'); start >= 0; start = text.indexOf('{', start + 1)) {
      int end = matchingBrace(text, start);
      if (end <= start) {
        // 第一个未闭合对象说明整体结构已经损坏，不再从内部片段猜测结果。
        return null;
      }
      JsonNode parsed = tryParseObject(text.substring(start, end + 1));
      if (parsed != null) {
        return parsed;
      }
    }
    return null;
  }

  /** 返回与 start 处左花括号匹配的右花括号下标，未闭合时返回 -1。 */
  private int matchingBrace(String text, int start) {
    int depth = 0;
    boolean inString = false;
    boolean escaped = false;

    for (int index = start; index < text.length(); index++) {
      char current = text.charAt(index);

      if (inString) {
        if (escaped) {
          escaped = false;
        } else if (current == '\\') {
          escaped = true;
        } else if (current == '"') {
          inString = false;
        }
        continue;
      }

      if (current == '"') {
        inString = true;
      } else if (current == '{') {
        depth++;
      } else if (current == '}') {
        depth--;
        if (depth == 0) {
          return index;
        }
      }
    }

    return -1;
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
