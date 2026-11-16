package com.labelhub.agent.zfr.runtime.tool;

import java.util.Objects;
import java.util.Set;

/**
 * 工具访问策略。
 *
 * 与 {@link RuntimeTool#isAvailable} 的分工：
 * isAvailable 描述「当前上下文是否具备执行条件」，本策略描述「当前调用者被授予了哪类能力」。
 * 工具列表展示和执行前各检查一次，避免模型调用未展示或已失效的能力。
 *
 * 作用域只能收窄：{@link #narrow(Set)} 返回的策略永远要求父策略先允许，
 * 子角色无法通过再次注册或伪造工具名扩大能力。
 */
@FunctionalInterface
public interface ToolAccessPolicy {

  /** 当前调用是否允许使用该工具。 */
  boolean allows(String toolName);

  /**
   * 在父策略之上进一步收窄到给定工具名。
   *
   * 这是「只能收窄」的唯一入口：新策略 = 父策略 && 名单命中，两者缺一不可。
   */
  default ToolAccessPolicy narrow(Set<String> allowedToolNames) {
    Objects.requireNonNull(allowedToolNames, "allowedToolNames");
    Set<String> allowed = Set.copyOf(allowedToolNames);

    return toolName -> allows(toolName) && toolName != null && allowed.contains(toolName);
  }

  /** 同时满足两个策略；用于叠加任务范围与角色范围。 */
  default ToolAccessPolicy and(ToolAccessPolicy other) {
    Objects.requireNonNull(other, "other");

    return toolName -> allows(toolName) && other.allows(toolName);
  }

  /** 未配置策略时的默认行为：全部允许。 */
  ToolAccessPolicy ALLOW_ALL = toolName -> true;
}
