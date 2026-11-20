package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.validation.SchemaFieldTree;

/** 按字段读取一个规范资料，不提供任意路径或执行能力。 */
public final class ReadSkillResourceTool extends AbstractSnapshotTool {
  public static final String NAME = "read_skill_resource";
  private final AssistantSkillCatalog catalog;
  private final String owner;
  public ReadSkillResourceTool(AssignmentSnapshot snapshot, ObjectMapper mapper,
      AssistantSkillCatalog catalog, String owner) {
    super(snapshot, mapper, NAME, "按当前字段读取 load_skill 返回的一份规范资料（细则/正反例），保留版本用于引用。每次只读一份。", parameters(mapper));
    this.catalog = catalog; this.owner = owner;
  }
  @Override public boolean isConcurrencySafe(JsonNode arguments) { return true; }
  @Override public void validateArguments(JsonNode arguments) {
    super.validateArguments(arguments);
    if (SchemaFieldTree.findField(snapshot.fields(), arguments.path("fieldName").asText("")) == null)
      throw new IllegalArgumentException("fieldName 必须来自当前表单");
  }
  @Override protected String render(JsonNode arguments) {
    String fieldName = arguments.path("fieldName").asText("");
    JsonNode field = SchemaFieldTree.findField(snapshot.fields(), fieldName);
    if (field == null) throw new IllegalArgumentException("fieldName 必须来自当前表单");
    var resource = catalog.resource(arguments.path("name").asText(""), owner,
        arguments.path("path").asText(""), fieldName, field.path("label").asText(""));
    ObjectNode result = objectMapper.valueToTree(resource.summary());
    result.put("name", arguments.path("name").asText());
    result.put("fieldName", fieldName);
    result.put("content", resource.content());
    return toJson(result);
  }
  private static ObjectNode parameters(ObjectMapper mapper) {
    ObjectNode result = mapper.createObjectNode().put("type", "object");
    ObjectNode props = result.putObject("properties");
    props.putObject("name").put("type", "string").put("description", "规范名称");
    props.putObject("path").put("type", "string").put("description", "索引返回的 references/文件名.md");
    props.putObject("fieldName").put("type", "string").put("description", "当前表单字段名称");
    result.putArray("required").add("name").add("path").add("fieldName");
    result.put("additionalProperties", false); return result;
  }
}
