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
  /** 模型输出不满足预审结果的语义契约。 */
  public static final String OUTPUT_INVALID = "AGENT_OUTPUT_INVALID";
  /** 规则快照不合法，无法进行确定性评分。 */
  public static final String RULE_INVALID = "AGENT_RULE_INVALID";
  /** 输入超出 prompt 体量上限，重试必然再次超限。 */
  public static final String INPUT_TOO_LARGE = "AGENT_INPUT_TOO_LARGE";
  /** 其他未分类的调用失败。 */
  public static final String CALL_FAILED = "AGENT_CALL_FAILED";

  private final String errorCode;
  private final boolean retryable;

  public AgentRuntimeException(String errorCode, String message) {
    this(errorCode, message, null);
  }

  public AgentRuntimeException(String errorCode, String message, Throwable cause) {
    this(errorCode, message, cause, defaultRetryable(errorCode));
  }

  /** 显式指定 retryable，用于同一错误码下按 HTTP 状态码细分的场景。 */
  public AgentRuntimeException(
      String errorCode, String message, Throwable cause, boolean retryable) {
    super(message, cause);
    this.errorCode = errorCode;
    this.retryable = retryable;
  }

  public String errorCode() {
    return errorCode;
  }

  /** 是否值得重试。配置/鉴权/输入超限类失败重试无意义，应直接落人工。 */
  public boolean retryable() {
    return retryable;
  }

  private static boolean defaultRetryable(String errorCode) {
    return switch (errorCode) {
      case CONFIG_INVALID, AUTH_FAILED, RULE_INVALID, INPUT_TOO_LARGE -> false;
      default -> true;
    };
  }
}
