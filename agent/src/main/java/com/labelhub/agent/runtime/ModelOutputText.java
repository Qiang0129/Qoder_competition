package com.labelhub.agent.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Iterator;

/**
 * 从模型原始响应中提取最终文本输出。
 *
 * <p>Responses API 的 {@code output} 数组里，{@code reasoning} 项的 {@code content[].text} 是思考过程，
 * 真正结果在 {@code message} 项的 {@code output_text} 中，必须按 {@code type} 精确匹配。
 */
public final class ModelOutputText {

  private ModelOutputText() {}

  /** 依次尝试顶层 {@code output_text}、最后一条 message 输出、递归兜底文本，均无则返回 null。 */
  public static String extract(JsonNode responseJson) {
    String outputText = text(responseJson, "output_text");
    if (isBlank(outputText)) {
      outputText = findMessageOutputText(responseJson == null ? null : responseJson.path("output"));
    }
    if (isBlank(outputText)) {
      outputText = findFirstText(responseJson);
    }
    return isBlank(outputText) ? null : outputText;
  }

  private static String findMessageOutputText(JsonNode output) {
    if (output == null || !output.isArray()) {
      return null;
    }
    // 从后往前取最后一条 message：部分兼容实现会返回多条 message，最终答案通常在最后；
    // 同一 message 的多个文本分片按顺序拼接。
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
        if (!isBlank(value)) {
          joined.append(value);
        }
      }
      if (joined.length() > 0) {
        return joined.toString();
      }
    }
    return null;
  }

  private static String findFirstText(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    if (node.isObject()) {
      // 兜底路径同样要跳过 reasoning，避免把思考文本当成结果。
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
        if (!isBlank(found)) {
          return found;
        }
      }
    }
    if (node.isArray()) {
      for (JsonNode child : node) {
        String found = findFirstText(child);
        if (!isBlank(found)) {
          return found;
        }
      }
    }
    return null;
  }

  private static String text(JsonNode node, String field) {
    if (node == null || field == null || !node.has(field) || node.get(field).isNull()) {
      return null;
    }
    JsonNode value = node.get(field);
    return value.isTextual() ? value.asText() : value.toString();
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
