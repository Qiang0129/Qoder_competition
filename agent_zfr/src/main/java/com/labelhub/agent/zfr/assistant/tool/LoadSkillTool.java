package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.validation.SchemaFieldTree;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog.LoadedSkill;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog.SkillSummary;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * 读取一份标注规范的全文。
 *
 * 系统提示词只注入规范目录（名称 + 适用场景），正文按需加载：
 * 一次性塞入全部规范会长期占用上下文预算，也会稀释当前问题的重点。
 */
public final class LoadSkillTool extends AbstractSnapshotTool {

  public static final String NAME = "load_skill";

  /** 单条规范正文的上限，超出时截断并明确告知模型。 */
  private static final int MAX_BODY_LENGTH = 8000;

  private final AssistantSkillCatalog catalog;
  /** 标注员标识：同时决定能看到哪些个人规范。 */
  private final String ownerId;

  public LoadSkillTool(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantSkillCatalog catalog,
      String ownerId
  ) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "按名称读取一条标注规范的完整判定口径。"
            + "系统提示词里只列出规范目录；需要具体细则时调用本工具，不要凭目录名猜测内容。",
        parameters(objectMapper)
    );
    this.catalog = catalog;
    this.ownerId = ownerId;
  }

  @Override
  public void validateArguments(JsonNode arguments) {
    super.validateArguments(arguments);

    String name = arguments.path("name").asText("").trim();

    if (name.isBlank()) {
      throw new IllegalArgumentException("name is required");
    }

    String fieldName = arguments.path("fieldName").asText("");
    if (!fieldName.isBlank() && SchemaFieldTree.findField(snapshot.fields(), fieldName) == null)
      throw new IllegalArgumentException("fieldName 必须来自当前表单");
    if (catalog.load(name, ownerId).isEmpty()) {
      throw new IllegalArgumentException(
          "unknown skill: " + name + "; available: " + availableNames());
    }
  }

  @Override
  protected String render(JsonNode arguments) {
    String name = arguments.path("name").asText("");

    Optional<LoadedSkill> skill = catalog.load(name, ownerId);

    if (skill.isEmpty()) {
      // 参数校验后目录可能刚被改动，这里仍按正常失败返回，不让整轮失败。
      throw new IllegalArgumentException("unknown skill: " + name);
    }

    SkillSummary summary = skill.get().summary();
    ObjectNode result = objectMapper.createObjectNode();
    result.put("name", summary.name());
    result.put("version", skill.get().version());
    result.put("description", summary.description());
    result.put("source", summary.source());

    if (summary.whenToUse() != null && !summary.whenToUse().isBlank()) {
      result.put("whenToUse", summary.whenToUse());
    }

    result.put("content", truncate(skill.get().body(), MAX_BODY_LENGTH));
    String fieldName = arguments.path("fieldName").asText("");
    if (!fieldName.isBlank()) {
      JsonNode field = SchemaFieldTree.findField(snapshot.fields(), fieldName);
      if (field == null) throw new IllegalArgumentException("当前字段已变化");
      result.set("resources", objectMapper.valueToTree(catalog.resources(name, ownerId, fieldName, field.path("label").asText(""))));
    } else result.put("resourceHint", "需要当前字段细则/正反例时，传 fieldName 获取匹配资料索引，再用 read_skill_resource 读取一份");
    return toJson(result);
  }

  private String availableNames() {
    List<SkillSummary> skills = catalog.list(ownerId);

    if (skills.isEmpty()) {
      return "(none configured)";
    }

    return skills.stream().map(SkillSummary::name).collect(Collectors.joining(", "));
  }

  private static ObjectNode parameters(ObjectMapper mapper) {
    ObjectNode parameters = mapper.createObjectNode();
    parameters.put("type", "object");
    ObjectNode properties = parameters.putObject("properties");
    properties.putObject("name")
        .put("type", "string")
        .put("description", "规范名，取自系统提示词里的规范目录");
    properties.putObject("fieldName").put("type", "string")
        .put("description", "可选，当前表单 fieldName；返回匹配该字段的规范资料索引，正文按需读取");
    parameters.putArray("required").add("name");
    parameters.put("additionalProperties", false);
    return parameters;
  }
}