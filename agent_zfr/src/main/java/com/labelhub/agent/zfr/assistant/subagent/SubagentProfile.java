package com.labelhub.agent.zfr.assistant.subagent;

import com.labelhub.agent.zfr.assistant.tool.GetAssignmentBriefTool;
import com.labelhub.agent.zfr.assistant.tool.GetCurrentDraftTool;
import com.labelhub.agent.zfr.assistant.tool.GetFormSchemaTool;
import com.labelhub.agent.zfr.assistant.tool.GetItemContentTool;
import com.labelhub.agent.zfr.assistant.tool.LoadSkillTool;
import com.labelhub.agent.zfr.assistant.tool.ValidateDraftAnswerTool;
import java.util.List;
import java.util.Optional;

/**
 * 子 Agent 角色。
 *
 * 三个角色分别只做一件事，工具名单只包含对应的只读工具：
 * 分工越窄，结论越容易核对，也越不容易重复主助手已经做过的工作。
 *
 * @param id          角色标识，模型在 checks 中使用
 * @param displayName 面向标注员的中文名
 * @param focus       职责描述，写进子 Agent 任务
 * @param tools       允许使用的工具名
 * @param maxSteps    该角色的步骤上限（仍受全局上限约束）
 * @param skills      是否在提示词里附带规范目录
 */
public record SubagentProfile(
    String id,
    String displayName,
    String focus,
    List<String> tools,
    int maxSteps,
    boolean skills
) {

  public static final String SPEC_ID = "spec";
  public static final String FIELD_ID = "field";
  public static final String EVIDENCE_ID = "evidence";

  /** 规范复核：只读规范与题目，不提供草稿校验，避免与字段角色重复。 */
  public static final SubagentProfile SPEC = new SubagentProfile(
      SPEC_ID,
      "规范复核",
      "对照团队/个人标注规范检查当前题目与草稿是否符合关键判定口径",
      List.of(
          GetAssignmentBriefTool.NAME,
          GetItemContentTool.NAME,
          GetFormSchemaTool.NAME,
          GetCurrentDraftTool.NAME,
          LoadSkillTool.NAME,
          "read_skill_resource"
      ),
      3,
      true
  );

  /** 字段一致性：以表单定义与系统校验器为准，不处理规范口径。 */
  public static final SubagentProfile FIELD = new SubagentProfile(
      FIELD_ID,
      "字段一致性复核",
      "检查草稿与表单字段定义是否一致：必填、枚举、长度、类型与字段间矛盾",
      List.of(
          GetAssignmentBriefTool.NAME,
          GetItemContentTool.NAME,
          GetFormSchemaTool.NAME,
          GetCurrentDraftTool.NAME,
          ValidateDraftAnswerTool.NAME
      ),
      3,
      false
  );

  /** 证据复核：只判断结论是否能从题目与已有数据中找到依据。 */
  public static final SubagentProfile EVIDENCE = new SubagentProfile(
      EVIDENCE_ID,
      "证据复核",
      "检查回答要点是否有题目或草稿依据，并区分明确依据、合理推断与无依据",
      List.of(
          GetAssignmentBriefTool.NAME,
          GetItemContentTool.NAME,
          GetFormSchemaTool.NAME,
          GetCurrentDraftTool.NAME
      ),
      2,
      false
  );

  public SubagentProfile {
    if (id == null || id.isBlank()) {
      throw new IllegalArgumentException("id must not be blank");
    }
    if (displayName == null || displayName.isBlank()) {
      throw new IllegalArgumentException("displayName must not be blank");
    }
    if (focus == null || focus.isBlank()) {
      throw new IllegalArgumentException("focus must not be blank");
    }
    if (maxSteps <= 0) {
      throw new IllegalArgumentException("maxSteps must be positive");
    }

    tools = List.copyOf(tools);
  }

  /** 默认分工：一次派发固定覆盖规范、字段、证据三个方面。 */
  public static List<SubagentProfile> defaults() {
    return List.of(SPEC, FIELD, EVIDENCE);
  }

  public static Optional<SubagentProfile> byId(String value) {
    if (value == null) {
      return Optional.empty();
    }

    String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);

    for (SubagentProfile profile : defaults()) {
      if (profile.id().equals(normalized)) {
        return Optional.of(profile);
      }
    }

    return Optional.empty();
  }
}
