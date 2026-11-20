package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.validation.SchemaFieldTree;

/**
 * 读取表单字段定义。
 * 为控制上下文长度，只保留与作答相关的字段属性，不返回布局细节。
 */
public final class GetFormSchemaTool extends AbstractSnapshotTool {

  public static final String NAME = "get_form_schema";

  private static final int MAX_SCHEMA_LENGTH = 6000;

  public GetFormSchemaTool(AssignmentSnapshot snapshot, ObjectMapper objectMapper) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "读取当前表单的字段定义：字段名、标题、控件类型、是否必填、最大长度、可选项、联动规则与校验器。"
            + "需要判断某个字段怎么填、有哪些选项或约束时调用它；字段较多时可传 fieldName 只查看匹配字段。",
        parameters(objectMapper)
    );
  }

  private static ObjectNode parameters(ObjectMapper mapper) {
    ObjectNode parameters = mapper.createObjectNode();
    parameters.put("type", "object");

    ObjectNode properties = parameters.putObject("properties");
    ObjectNode fieldName = properties.putObject("fieldName");
    fieldName.put("type", "string");
    fieldName.put("description", "可选，按字段名或标题模糊匹配");

    parameters.putArray("required");
    parameters.put("additionalProperties", false);
    return parameters;
  }

  @Override
  public boolean isConcurrencySafe(JsonNode arguments) { return true; }

  @Override
  protected String render(JsonNode arguments) {
    String keyword = arguments.path("fieldName").asText("").trim().toLowerCase();
    ObjectNode result = objectMapper.createObjectNode();
    result.put("fieldCount", snapshot.fields().size());
    if (!keyword.isEmpty()) {
      result.put("filter", keyword);
    }

    ArrayNode compact = objectMapper.createArrayNode();
    for (JsonNode field : SchemaFieldTree.flattenFieldList(snapshot.fields())) {
      if (!field.isObject()) {
        continue;
      }
      if (!keyword.isEmpty() && !matches(field, keyword)) {
        continue;
      }
      compact.add(compactField(field));
    }

    String serialized = toJson(compact);
    if (serialized.length() > MAX_SCHEMA_LENGTH) {
      result.put("truncated", true);
      result.put("fields", truncate(serialized, MAX_SCHEMA_LENGTH));
    } else {
      result.put("truncated", false);
      result.set("fields", compact);
    }

    return toJson(result);
  }

  private boolean matches(JsonNode field, String keyword) {
    return text(field, "fieldName").toLowerCase().contains(keyword)
        || text(field, "label").toLowerCase().contains(keyword);
  }

  private ObjectNode compactField(JsonNode field) {
    ObjectNode item = objectMapper.createObjectNode();
    item.put("fieldName", text(field, "fieldName"));
    item.put("label", text(field, "label"));
    item.put("kind", text(field, "kind"));
    item.put("semanticType", semanticType(field));
    item.put("required", field.path("required").asBoolean(false));

    int maxLength = field.path("maxLength").asInt(0);
    if (maxLength > 0) {
      item.put("maxLength", maxLength);
    }

    JsonNode options = field.path("options");
    if (options.isArray()) {
      ArrayNode compactOptions = objectMapper.createArrayNode();
      for (JsonNode option : options) {
        ObjectNode compactOption = objectMapper.createObjectNode();
        compactOption.put("value", text(option, "value"));
        compactOption.put("label", text(option, "label"));
        compactOptions.add(compactOption);
      }
      item.set("options", compactOptions);
    }

    copyIfPresent(field, item, "reactions");
    copyIfPresent(field, item, "validators");
    copyIfPresent(field, item, "validations");

    return item;
  }

  private void copyIfPresent(JsonNode source, ObjectNode target, String field) {
    JsonNode value = source.path(field);
    if (value.isArray() ? !value.isEmpty() : value.isObject() && value.size() > 0) {
      target.set(field, value.deepCopy());
    }
  }

  private String semanticType(JsonNode field) {
    String semanticType = text(field, "semanticType");
    if (!semanticType.isBlank()) {
      return semanticType;
    }

    switch (text(field, "kind")) {
      case "single-choice":
        return "single_choice";
      case "multi-choice":
        return "multi_choice";
      case "json-editor":
        return "json";
      case "file-upload":
        return "file";
      case "llm-trigger":
        return "llm";
      case "show-item":
        return "display";
      case "group":
      case "multi-tab":
        return "layout";
      default:
        return "text";
    }
  }

  private String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isTextual() ? value.asText() : "";
  }
}
