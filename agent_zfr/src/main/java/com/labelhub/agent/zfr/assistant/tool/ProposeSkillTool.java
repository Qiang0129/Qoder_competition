package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillBridge;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillProposal;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import java.util.UUID;

/**
 * 提交一条待确认的规范草稿。
 *
 * 与 propose_patches 的边界一致：agent 只整理内容和校验参数，
 * 真正写入规范库必须由标注员在卡片上确认后经 backend 触发，
 * 模型无法绕过确认直接改文件。
 */
public final class ProposeSkillTool extends AbstractSnapshotTool {

  public static final String NAME = "propose_skill";

  private static final int MAX_NAME_LENGTH = 64;

  private final AssistantSkillCatalog catalog;
  private final String ownerId;
  private final AssistantSkillBridge bridge;

  public ProposeSkillTool(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantSkillCatalog catalog,
      String ownerId,
      AssistantSkillBridge bridge
  ) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "把标注员的要求整理成一条可复用规范（Skill）草稿，界面会展示成待确认卡片。"
            + "只在标注员明确说「记成规范 / 保存到规范库 / 以后都按这个」时使用；"
            + "工具不会写入规范库，必须由标注员确认。",
        parameters(objectMapper)
    );
    this.catalog = catalog;
    this.ownerId = ownerId;
    this.bridge = bridge;
  }

  /** 没有标注员身份时无法确定个人规范目录，直接不展示。 */
  @Override
  public boolean isAvailable(ToolExecutionContext context) {
    return context != null && ownerId != null && !ownerId.isBlank();
  }

  @Override
  public void validateArguments(JsonNode arguments) {
    super.validateArguments(arguments);

    String name = arguments.path("name").asText("").trim();

    if (name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
      throw new IllegalArgumentException(
          "name 需为 1-" + MAX_NAME_LENGTH + " 个字符，使用小写字母、数字和短横线");
    }

    String normalized = AssistantSkillCatalog.normalizeName(name);

    if (normalized == null) {
      throw new IllegalArgumentException(
          "name 只能包含小写字母、数字和短横线，且以字母或数字开头");
    }

    if (catalog.ownsBuiltinName(normalized)) {
      throw new IllegalArgumentException(
          "规范名 " + normalized + " 已被团队规范占用，请换一个名称");
    }

    String description = arguments.path("description").asText("").trim();

    if (description.isEmpty()
        || description.length() > AssistantSkillCatalog.MAX_DESCRIPTION_LENGTH) {
      throw new IllegalArgumentException(
          "description 需为 1-" + AssistantSkillCatalog.MAX_DESCRIPTION_LENGTH + " 个字符");
    }

    String whenToUse = arguments.path("whenToUse").asText("").trim();

    if (whenToUse.length() > AssistantSkillCatalog.MAX_WHEN_TO_USE_LENGTH) {
      throw new IllegalArgumentException(
          "whenToUse 最多 " + AssistantSkillCatalog.MAX_WHEN_TO_USE_LENGTH + " 个字符");
    }

    String content = arguments.path("content").asText("").trim();

    if (content.isEmpty()) {
      throw new IllegalArgumentException("content 不能为空");
    }
    if (content.length() > AssistantSkillCatalog.MAX_BODY_LENGTH) {
      throw new IllegalArgumentException(
          "content 最多 " + AssistantSkillCatalog.MAX_BODY_LENGTH + " 个字符，请精简规范正文");
    }
  }

  @Override
  protected String render(JsonNode arguments) {
    throw new UnsupportedOperationException("propose_skill requires the call id");
  }

  @Override
  protected String render(JsonNode arguments, String callId) {
    String name = AssistantSkillCatalog.normalizeName(arguments.path("name").asText(""));
    String description = arguments.path("description").asText("").trim();
    String whenToUse = arguments.path("whenToUse").asText("").trim();
    String content = arguments.path("content").asText("").trim();
    var before = catalog.load(name, ownerId).filter(skill -> AssistantSkillCatalog.SOURCE_PERSONAL.equals(skill.summary().source()));
    boolean existing = before.isPresent();

    String proposalId = UUID.randomUUID().toString();
    bridge.propose(new AssistantSkillProposal(
        proposalId, callId, name, description, whenToUse, content, existing,
        before.map(AssistantSkillCatalog.LoadedSkill::version).orElse("missing"),
        before.map(skill -> skill.summary().description()).orElse(""),
        before.map(skill -> skill.summary().whenToUse()).orElse(""),
        before.map(AssistantSkillCatalog.LoadedSkill::body).orElse("")));

    return "已向界面提交规范草稿（proposalId=" + proposalId + "，名称=" + name + "）。"
        + "系统不会自动保存，标注员需要在卡片上确认后才会写入规范库；"
        + "请说明这条规范打算覆盖什么情况，并提醒他确认。";
  }

  private static ObjectNode parameters(ObjectMapper mapper) {
    ObjectNode parameters = mapper.createObjectNode();
    parameters.put("type", "object");

    ObjectNode properties = parameters.putObject("properties");
    properties.putObject("name")
        .put("type", "string")
        .put("description", "规范名：小写字母、数字和短横线，最多 64 字符，例如 choice-order");
    properties.putObject("description")
        .put("type", "string")
        .put("description", "一句话说明这条规范的用途，展示在规范库里，最多 200 字");
    properties.putObject("whenToUse")
        .put("type", "string")
        .put("description", "可选：什么情况下应加载这条规范，最多 200 字");
    properties.putObject("content")
        .put("type", "string")
        .put("description", "规范正文（Markdown）：写通用的判定口径、步骤和反例，"
            + "不要写本次作业的题目原文或具体答案；最多 8000 字符");

    parameters.putArray("required").add("name").add("description").add("content");
    parameters.put("additionalProperties", false);
    return parameters;
  }
}