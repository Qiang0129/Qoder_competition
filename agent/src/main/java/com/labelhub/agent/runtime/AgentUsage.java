package com.labelhub.agent.runtime;

/** 一次 Turn 的 token 用量，模型未返回 usage 时字段为 null。 */
public record AgentUsage(Integer inputTokens, Integer outputTokens, Integer totalTokens) {

  public static AgentUsage empty() {
    return new AgentUsage(null, null, null);
  }
}
