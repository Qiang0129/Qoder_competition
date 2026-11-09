package com.labelhub.agent.zfr.assistant.validation;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;

/**
 * Schema 字段树工具。
 *
 * group 使用 children 承载子字段，multi-tab 使用 componentProps.tabs[].children；
 * 与 backend 的 SchemaFieldTree 保持一致的遍历顺序，避免两处校验结果不同。
 */
public final class SchemaFieldTree {

  private SchemaFieldTree() {}

  public static List<JsonNode> flattenFieldList(JsonNode fields) {
    List<JsonNode> result = new ArrayList<>();
    appendFields(result, fields);
    return result;
  }

  public static JsonNode findField(JsonNode fields, String fieldName) {
    if (fieldName == null || fieldName.isBlank()) {
      return null;
    }
    for (JsonNode field : flattenFieldList(fields)) {
      if (fieldName.equals(text(field, "fieldName"))) {
        return field;
      }
    }
    return null;
  }

  private static void appendFields(List<JsonNode> result, JsonNode fields) {
    if (fields == null || !fields.isArray()) {
      return;
    }

    for (JsonNode field : fields) {
      if (!field.isObject()) {
        continue;
      }

      result.add(field);

      if ("multi-tab".equals(text(field, "kind"))) {
        JsonNode tabs = field.path("componentProps").path("tabs");
        if (tabs.isArray()) {
          for (JsonNode tab : tabs) {
            appendFields(result, tab.path("children"));
          }
        }
        if (!tabs.isArray() || tabs.isEmpty()) {
          appendFields(result, field.path("children"));
        }
      } else {
        appendFields(result, field.path("children"));
      }
    }
  }

  private static String text(JsonNode node, String field) {
    if (node == null || field == null || !node.has(field) || node.get(field).isNull()) {
      return "";
    }
    JsonNode value = node.get(field);
    String text = value.isTextual() ? value.asText() : value.toString();
    return text == null ? "" : text.trim();
  }
}
