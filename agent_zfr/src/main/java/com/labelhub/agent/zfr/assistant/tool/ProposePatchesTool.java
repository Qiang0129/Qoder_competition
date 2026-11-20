package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.patch.AssistantEvidence;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.patch.AssistantPatchBridge;
import com.labelhub.agent.zfr.assistant.patch.AssistantPatchProposal;
import com.labelhub.agent.zfr.assistant.validation.SchemaFieldTree;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * 提交结构化的字段填写建议。
 *
 * 与「直接写答案」的区别：工具只产出经过校验的 proposal，推送前端后由标注员
 * 点「应用到草稿」；agent 侧没有任何写入权限，也不存在绕过确认的路径。
 */
public final class ProposePatchesTool extends AbstractSnapshotTool {

  public static final String NAME = "propose_patches";

  private static final int MAX_PATCHES = 8;
  private static final int MAX_SUMMARY_LENGTH = 500;
  private static final int MAX_REASON_LENGTH = 300;

  /** 这些字段只是布局容器，本身不承载答案。 */
  private static final List<String> LAYOUT_KINDS = List.of("group", "multi-tab", "show-item");

  private final AssistantPatchBridge bridge;
  private final AssistantSkillCatalog catalog;
  private final String owner;

  public ProposePatchesTool(AssignmentSnapshot snapshot, ObjectMapper objectMapper, AssistantPatchBridge bridge) {
    this(snapshot, objectMapper, bridge, null, null);
  }

  public ProposePatchesTool(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantPatchBridge bridge,
      AssistantSkillCatalog catalog,
      String owner
  ) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "把「建议填写哪些字段、建议值是什么」提交为结构化结果，界面会显示成待确认的字段建议卡片。"
            + "只在标注员明确希望你给出具体填写建议时使用；工具不会写入草稿，必须由标注员确认。",
        parameters(objectMapper)
    );
    this.bridge = bridge;
    this.catalog = catalog; this.owner = owner;
  }

  /** 作业不可编辑时没有可落地的建议，直接不展示。 */
  @Override
  public boolean isAvailable(ToolExecutionContext context) {
    return context != null && snapshot.editable();
  }

  @Override
  public void validateArguments(JsonNode arguments) {
    super.validateArguments(arguments);

    String summary = arguments.path("summary").asText("").trim();

    if (summary.isEmpty() || summary.length() > MAX_SUMMARY_LENGTH) {
      throw new IllegalArgumentException("summary 需为 1-" + MAX_SUMMARY_LENGTH + " 个字符");
    }

    JsonNode patches = arguments.path("patches");

    if (!patches.isArray() || patches.isEmpty()) {
      throw new IllegalArgumentException("patches 至少需要一条建议");
    }

    if (patches.size() > MAX_PATCHES) {
      throw new IllegalArgumentException("patches 最多 " + MAX_PATCHES + " 条");
    }

    for (int index = 0; index < patches.size(); index++) {
      JsonNode patch = patches.get(index);

      if (!patch.isObject()) {
        throw new IllegalArgumentException("patches[" + index + "] 必须是对象");
      }

      String fieldPath = patch.path("fieldPath").asText("").trim();
      JsonNode field = requireWritableField(fieldPath, index);
      normalizeValue(field, patch.get("value"), fieldPath);
      AssistantEvidence.evidence(patch.path("evidence"), snapshot, objectMapper);
      AssistantEvidence.rule(patch.path("ruleBasis"), field, fieldPath, catalog, owner, objectMapper);

      String reason = patch.path("reason").asText("").trim();

      if (reason.isEmpty() || reason.length() > MAX_REASON_LENGTH) {
        throw new IllegalArgumentException(
            "patches[" + index + "].reason 需为 1-" + MAX_REASON_LENGTH + " 个字符");
      }

      JsonNode confidence = patch.path("confidence");

      if (!confidence.isMissingNode() && !confidence.isNull()) {
        if (!confidence.isNumber() || confidence.asDouble() < 0 || confidence.asDouble() > 1) {
          throw new IllegalArgumentException("patches[" + index + "].confidence 需为 0-1 之间的数字");
        }
      }
    }
  }

  @Override
  protected String render(JsonNode arguments) {
    throw new UnsupportedOperationException("propose_patches requires the call id");
  }

  @Override
  protected String render(JsonNode arguments, String callId) {
    String summary = arguments.path("summary").asText("").trim();
    List<AssistantPatchProposal.Item> items = new ArrayList<>();

    for (JsonNode patch : arguments.path("patches")) {
      String fieldPath = patch.path("fieldPath").asText("").trim();
      JsonNode field = requireWritableField(fieldPath, -1);
      JsonNode value = normalizeValue(field, patch.get("value"), fieldPath);
      JsonNode confidence = patch.path("confidence");

      items.add(new AssistantPatchProposal.Item(
          fieldPath,
          text(field, "label"),
          value,
          patch.path("reason").asText("").trim(),
          confidence.isNumber() ? confidence.asDouble() : null,
          AssistantEvidence.evidence(patch.path("evidence"), snapshot, objectMapper),
          AssistantEvidence.rule(patch.path("ruleBasis"), field, fieldPath, catalog, owner, objectMapper)
      ));
    }

    String proposalId = UUID.randomUUID().toString();
    bridge.propose(new AssistantPatchProposal(proposalId, callId, summary, items));

    return "已向界面提交 " + items.size() + " 条字段建议（proposalId=" + proposalId + "）。"
        + "系统不会自动写入草稿，必须由标注员在卡片上确认；"
        + "请用文字说明建议依据与需要人工复核的风险，不要声称已经修改草稿。";
  }

  private JsonNode requireWritableField(String fieldPath, int index) {
    if (fieldPath.isEmpty()) {
      throw new IllegalArgumentException("fieldPath 不能为空");
    }

    JsonNode field = SchemaFieldTree.findField(snapshot.fields(), fieldPath);

    if (field == null) {
      throw new IllegalArgumentException(
          (index >= 0 ? "patches[" + index + "]." : "") + "fieldPath 不存在: " + fieldPath);
    }

    if (LAYOUT_KINDS.contains(text(field, "kind"))) {
      throw new IllegalArgumentException("fieldPath 指向布局字段，不承载答案: " + fieldPath);
    }

    return field;
  }

  /**
   * 按字段类型校验并规范化建议值。
   *
   * 只对能确定语义的控件做严格校验：选项必须存在、文本不超长、附件不允许生成。
   * 未识别的控件按文本处理，避免因新增控件把工具整体卡死。
   */
  private JsonNode normalizeValue(JsonNode field, JsonNode value, String fieldPath) {
    if (value == null || value.isNull()) {
      throw new IllegalArgumentException("fieldPath " + fieldPath + " 的建议值不能为空");
    }

    String kind = text(field, "kind");

    switch (kind) {
      case "file-upload":
        throw new IllegalArgumentException("附件字段不能由助手给出建议值: " + fieldPath);

      case "single-choice":
      case "radio":
        requireTextValue(value, fieldPath);
        requireOption(field, value.asText(), fieldPath);
        return value;

      case "multi-choice":
      case "checkbox":
        return normalizeMultiChoice(field, value, fieldPath);

      case "json-editor":
        return value.deepCopy();

      default:
        requireTextValue(value, fieldPath);
        return normalizeText(field, value.asText(), fieldPath);
    }
  }

  private JsonNode normalizeMultiChoice(JsonNode field, JsonNode value, String fieldPath) {
    if (!value.isArray() || value.isEmpty()) {
      throw new IllegalArgumentException("多选字段 " + fieldPath + " 的建议值必须是非空数组");
    }

    for (JsonNode item : value) {
      if (!item.isTextual()) {
        throw new IllegalArgumentException("多选字段 " + fieldPath + " 的选项必须是字符串");
      }
      requireOption(field, item.asText(), fieldPath);
    }

    return value.deepCopy();
  }

  private JsonNode normalizeText(JsonNode field, String value, String fieldPath) {
    if (value.isBlank()) {
      throw new IllegalArgumentException("字段 " + fieldPath + " 的建议值不能为空白");
    }

    int maxLength = field.path("maxLength").asInt(0);

    if (maxLength > 0 && value.length() > maxLength) {
      throw new IllegalArgumentException(
          "字段 " + fieldPath + " 的建议值超过 maxLength=" + maxLength);
    }

    return objectMapper.getNodeFactory().textNode(value);
  }

  private void requireTextValue(JsonNode value, String fieldPath) {
    if (!value.isTextual()) {
      throw new IllegalArgumentException("字段 " + fieldPath + " 的建议值必须是字符串");
    }
  }

  private void requireOption(JsonNode field, String value, String fieldPath) {
    for (JsonNode option : field.path("options")) {
      if (value.equals(option.path("value").asText())) {
        return;
      }
    }

    throw new IllegalArgumentException("字段 " + fieldPath + " 没有选项: " + value);
  }

  private String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isTextual() ? value.asText() : "";
  }

  private static ObjectNode parameters(ObjectMapper mapper) {
    ObjectNode parameters = mapper.createObjectNode();
    parameters.put("type", "object");

    ObjectNode properties = parameters.putObject("properties");
    properties.putObject("summary")
        .put("type", "string")
        .put("description", "一句话说明这组建议的依据，展示在卡片顶部");

    ObjectNode patches = properties.putObject("patches");
    patches.put("type", "array");
    patches.put("minItems", 1);
    patches.put("maxItems", MAX_PATCHES);
    patches.put("description", "字段建议列表，字段名必须来自 get_form_schema");

    ObjectNode item = patches.putObject("items");
    item.put("type", "object");
    ObjectNode itemProperties = item.putObject("properties");
    itemProperties.putObject("fieldPath")
        .put("type", "string")
        .put("description", "目标字段的 fieldName");
    itemProperties.putObject("value")
        .put("description", "建议值：文本/单选填字符串，多选填字符串数组，JSON 字段可直接给对象");
    itemProperties.putObject("reason")
        .put("type", "string")
        .put("description", "为什么建议这样填写，最多 300 字");
    itemProperties.putObject("confidence")
        .put("type", "number")
        .put("description", "可选，0-1 之间的把握程度");
    ObjectNode evidence = itemProperties.putObject("evidence").put("type", "object");
    ObjectNode ep = evidence.putObject("properties");
    ep.putObject("status").put("type", "string").putArray("enum").add("quoted").add("insufficient");
    ep.putObject("sourcePointer").put("type", "string").put("description", "get_item_content 返回的原文 JSON Pointer；quoted 时必填");
    ep.putObject("quote").put("type", "string").put("description", "当前题目原文的连续摘录，最多400字符；quoted 时必填");
    ep.putObject("note").put("type", "string").put("description", "证据不足的具体原因；不要臆造媒体内容");
    evidence.putArray("required").add("status"); evidence.put("additionalProperties", false);
    ObjectNode rule = itemProperties.putObject("ruleBasis").put("type", "object");
    ObjectNode rp = rule.putObject("properties");
    rp.putObject("kind").put("type", "string").putArray("enum").add("field").add("skill");
    rp.putObject("quote").put("type", "string").put("description", "字段定义或规范正文的连续摘录，最多400字符");
    rp.putObject("skillName").put("type", "string");
    rp.putObject("path").put("type", "string").put("description", "SKILL.md 或资料索引的 references/文件名.md");
    rp.putObject("version").put("type", "string").put("description", "规范读取工具返回的真实版本，skill 时必填");
    rule.putArray("required").add("kind").add("quote"); rule.put("additionalProperties", false);
    item.putArray("required").add("fieldPath").add("value").add("reason").add("evidence");
    item.put("additionalProperties", false);

    parameters.putArray("required").add("summary").add("patches");
    parameters.put("additionalProperties", false);
    return parameters;
  }
}
