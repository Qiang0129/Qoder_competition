package com.labelhub.agent.runtime;

/**
 * Agent 执行入口：把一次业务请求变成一个可观测的 Turn 结果。
 *
 * <p>最小版本只支持单轮、无工具调用的结构化输出；多轮与工具能力后续在此接口上扩展，调用方无需改动。
 */
public interface AgentRuntime {

  AgentTurnResult runTurn(AgentTurnRequest request);
}
