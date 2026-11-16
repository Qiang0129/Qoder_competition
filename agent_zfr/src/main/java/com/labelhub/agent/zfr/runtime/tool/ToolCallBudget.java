package com.labelhub.agent.zfr.runtime.tool;

/**
 * 一次执行中的工具调用预算。
 *
 * 与权限策略的分工：权限决定「能不能用」，预算决定「还能用几次」。
 * 子 Agent 的调用次数必须由宿主控制，不能依赖模型自觉。
 */
@FunctionalInterface
public interface ToolCallBudget {

  /** 尝试占用一次调用；预算已用完时返回 false。 */
  boolean tryAcquire();

  /** 未配置预算时的默认行为：不限次数。 */
  ToolCallBudget UNLIMITED = () -> true;
}
