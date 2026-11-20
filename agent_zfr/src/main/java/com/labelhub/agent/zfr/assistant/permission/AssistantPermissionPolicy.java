package com.labelhub.agent.zfr.assistant.permission;

import com.labelhub.agent.zfr.assistant.tool.AskUserQuestionTool;
import com.labelhub.agent.zfr.assistant.tool.DelegateReviewTool;
import com.labelhub.agent.zfr.assistant.tool.ProposePatchesTool;
import com.labelhub.agent.zfr.assistant.tool.ProposeSkillTool;
import com.labelhub.agent.zfr.assistant.tool.ReadHistoryEventTool;
import com.labelhub.agent.zfr.assistant.tool.SearchHistoryTool;
import com.labelhub.agent.zfr.runtime.tool.ToolAccessPolicy;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 标注助手的工具权限。
 *
 * 权限由 backend 在已校验登录身份与作业状态后随请求下发，模型无法自行扩权：
 * 只读工具只需要 read，主动提问需要 interact，字段建议需要 propose，
 * 历史检索需要 history（只能检索本人会话，见 backend 的查询条件），
 * 规范草稿需要 skill（只能落到标注员自己的规范库），
 * 子 Agent 复核需要 review（只能派发只读角色，且受并发与调用预算限制）。
 */
public final class AssistantPermissionPolicy implements ToolAccessPolicy {

  public static final String READ = "read";
  public static final String INTERACT = "interact";
  public static final String PROPOSE = "propose";
  public static final String HISTORY = "history";
  public static final String SKILL = "skill";
  public static final String REVIEW = "review";

  /** 工具名 → 所需权限；未列出的工具一律按只读处理。 */
  private static final Map<String, String> REQUIRED = Map.of(
      AskUserQuestionTool.NAME, INTERACT,
      ProposePatchesTool.NAME, PROPOSE,
      SearchHistoryTool.NAME, HISTORY,
      ReadHistoryEventTool.NAME, HISTORY,
      ProposeSkillTool.NAME, SKILL,
      "subagent", REVIEW,
      "fork_agent", REVIEW,
      DelegateReviewTool.NAME, REVIEW
  );

  private final Set<String> granted;

  private AssistantPermissionPolicy(Set<String> granted) {
    this.granted = Set.copyOf(granted);
  }

  /**
   * 由请求下发的权限构造策略。
   *
   * 未声明权限（旧版 backend）时只授予只读与主动提问：
   * 少给能力只会让模型少用一个工具，不会产生越权写入。
   */
  public static AssistantPermissionPolicy of(List<String> permissions) {
    Set<String> granted = new LinkedHashSet<>();
    granted.add(READ);
    granted.add(INTERACT);

    if (permissions != null) {
      for (String permission : permissions) {
        if (permission == null || permission.isBlank()) {
          continue;
        }
        granted.add(permission.trim().toLowerCase(Locale.ROOT));
      }
    }

    return new AssistantPermissionPolicy(granted);
  }

  public boolean grants(String permission) {
    return granted.contains(permission);
  }

  /**
   * 收窄到给定权限：返回新策略且只保留交集。
   *
   * 子 Agent 只能用这个方法派生权限，不会因为父角色被授予 propose/skill
   * 就获得写入能力；已授予集合为空时也不会回退到默认权限。
   */
  public AssistantPermissionPolicy restrictTo(Set<String> allowed) {
    Set<String> kept = new LinkedHashSet<>(granted);
    kept.retainAll(allowed);
    return new AssistantPermissionPolicy(kept);
  }

  @Override
  public boolean allows(String toolName) {
    return granted.contains(REQUIRED.getOrDefault(toolName, READ));
  }
}
