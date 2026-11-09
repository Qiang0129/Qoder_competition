package com.labelhub.agent.zfr.runtime.llm;

import java.util.Objects;

/**
 * 模型调用失败的信息。
 *
 * @param code                 错误分类
 * @param message              错误说明
 * @param status               HTTP 状态码，未知时为 null
 * @param providerRetryAfterMs 服务方建议的重试等待时间，未知时为 null
 * @param requestId            服务方请求 ID，未知时为 null
 */
public record LlmFailure(
    String code,
    String message,
    Integer status,
    Long providerRetryAfterMs,
    String requestId
) {

  /** 服务端明确确认模型输入超过上下文窗口，不等同于一般请求大小错误。 */
  public static final String CONTEXT_WINDOW_EXCEEDED = "CONTEXT_WINDOW_EXCEEDED";

  public LlmFailure {
    Objects.requireNonNull(code, "code");
    Objects.requireNonNull(message, "message");

    if (code.isBlank()) {
      throw new IllegalArgumentException("code must not be blank");
    }

    if (providerRetryAfterMs != null && providerRetryAfterMs < 0) {
      throw new IllegalArgumentException("providerRetryAfterMs must not be negative");
    }
  }

  public LlmFailure(String code, String message) {
    this(code, message, null, null, null);
  }
}
