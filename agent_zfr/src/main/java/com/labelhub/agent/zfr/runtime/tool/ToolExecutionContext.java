package com.labelhub.agent.zfr.runtime.tool;

import java.util.Objects;

/**
 * 后端提供的工具执行上下文。
 * 身份信息应来自已经验证的会话，而不是模型生成的工具参数。
 */
public record ToolExecutionContext(
    String agentId,
    String userId,
    String sessionId,
    long turn,
    long step
) {

  public ToolExecutionContext {
    requireText(agentId, "agentId");
    requireText(userId, "userId");
    requireText(sessionId, "sessionId");

    if (turn < 0 || step < 0) {
      throw new IllegalArgumentException("turn and step must not be negative");
    }
  }

  private static void requireText(String value, String name) {
    Objects.requireNonNull(value, name);

    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
