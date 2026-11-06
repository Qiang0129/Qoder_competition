package com.labelhub.agent.runtime;

/**
 * Agent Runtime 的统一异常，携带稳定错误码，便于上报后端并区分失败原因。
 *
 * <p>错误码前缀统一为 {@code AGENT_}，避免与业务侧错误码混淆。
 */
public class AgentRuntimeException extends RuntimeException {

  /** 模型配置缺失或不合法。 */
  public static final String CONFIG_INVALID = "AGENT_CONFIG_INVALID";
  /** 鉴权失败（401/403）。 */
  public static final String AUTH_FAILED = "AGENT_AUTH_FAILED";
  /** 触发限流（429）。 */
  public static final String RATE_LIMITED = "AGENT_RATE_LIMITED";
  /** 请求超时。 */
  public static final String TIMEOUT = "AGENT_TIMEOUT";
  /** 模型服务返回其他 HTTP 错误。 */
  public static final String MODEL_HTTP_ERROR = "AGENT_MODEL_HTTP_ERROR";
  /** 模型服务不可达（连接失败、DNS 错误等）。 */
  public static final String MODEL_UNAVAILABLE = "AGENT_MODEL_UNAVAILABLE";
  /** 模型响应为空或不含文本输出。 */
  public static final String EMPTY_OUTPUT = "AGENT_EMPTY_OUTPUT";
  /** 其他未分类的调用失败。 */
  public static final String CALL_FAILED = "AGENT_CALL_FAILED";

  private final String errorCode;

  public AgentRuntimeException(String errorCode, String message) {
    this(errorCode, message, null);
  }

  public AgentRuntimeException(String errorCode, String message, Throwable cause) {
    super(message, cause);
    this.errorCode = errorCode;
  }

  public String errorCode() {
    return errorCode;
  }
}
