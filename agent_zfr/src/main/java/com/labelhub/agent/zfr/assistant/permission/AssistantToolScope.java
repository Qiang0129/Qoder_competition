package com.labelhub.agent.zfr.assistant.permission;

import com.labelhub.agent.zfr.runtime.tool.ToolAccessPolicy;
import java.util.Collection;
import java.util.Objects;
import java.util.Set;

/**
 * 一次执行的工具作用域：任务 + 角色 + 权限 + 工具名单。
 *
 * 主助手拿到「聊天」任务的全部已授权工具；子 Agent 通过 {@link #narrowed} 派生，
 * 派生结果同时满足「父作用域允许」和「子角色名单命中」，且权限只保留只读，
 * 因此子级无论如何都无法获得写入、提问或历史检索能力。
 *
 * @param task        任务标识，例如 chat / review
 * @param role        角色标识，例如 main / subagent:spec
 * @param permissions backend 下发的权限集合
 * @param allowedTools 额外工具名单；null 表示不按名称收窄
 */
public record AssistantToolScope(
    String task,
    String role,
    AssistantPermissionPolicy permissions,
    Set<String> allowedTools
) implements ToolAccessPolicy {

  public static final String ROLE_MAIN = "main";

  public AssistantToolScope {
    Objects.requireNonNull(task, "task");
    Objects.requireNonNull(role, "role");
    Objects.requireNonNull(permissions, "permissions");

    if (task.isBlank() || role.isBlank()) {
      throw new IllegalArgumentException("task and role must not be blank");
    }

    allowedTools = allowedTools == null ? null : Set.copyOf(allowedTools);
  }

  /** 主助手作用域：工具由权限决定，不再按名称收窄。 */
  public static AssistantToolScope main(String task, AssistantPermissionPolicy permissions) {
    return new AssistantToolScope(task, ROLE_MAIN, permissions, null);
  }

  /** 同一轮只允许收窄任务能力，不能把 backend 权限重新放大。 */
  public AssistantToolScope forTaskMode(String mode) {
    if ("review".equals(mode)) return this;
    Set<String> basic = new java.util.LinkedHashSet<>(Set.of(
        "get_assignment_brief", "get_item_content", "get_form_schema", "get_current_draft",
        "validate_draft_answer", "load_skill", "read_skill_resource", "get_rework_feedback",
        "ask_user_question", "propose_patches", "read_tool_result", "submit_findings"));
    if (allowedTools != null) basic.retainAll(allowedTools);
    return new AssistantToolScope(task, role, permissions, basic);
  }

  public boolean isMain() {
    return ROLE_MAIN.equals(role);
  }

  /**
   * 派生子 Agent 作用域。
   *
   * 权限统一收窄到只读，工具名单与父级取交集；即便父作用域放在模型侧，
   * 子 Agent 也不会获得 propose / skill / history / interact。
   */
  public AssistantToolScope narrowed(String childRole, Collection<String> tools) {
    Objects.requireNonNull(childRole, "childRole");
    Objects.requireNonNull(tools, "tools");

    Set<String> next = new java.util.LinkedHashSet<>(tools);

    if (allowedTools != null) {
      next.retainAll(allowedTools);
    }

    return new AssistantToolScope(
        task,
        childRole,
        permissions.restrictTo(Set.of(AssistantPermissionPolicy.READ)),
        next);
  }

  /** 工具是否可以注册与调用：权限允许且名单命中。 */
  @Override
  public boolean allows(String toolName) {
    if (toolName == null) {
      return false;
    }

    return permissions.allows(toolName)
        && (allowedTools == null || allowedTools.contains(toolName));
  }
}
