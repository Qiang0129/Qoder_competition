package com.labelhub.agent.review;

import com.labelhub.agent.runtime.AgentRuntimeException;

/**
 * 备用模型路由的纯策略判断，供 {@link AiReviewOrchestrator} 复用，避免把整套编排逻辑再抄一份。
 *
 * <p>切换口径：输出非法/空输出必须等主组完成一次修复后才允许切换；超时、限流、模型不可达，
 * 或可重试的模型 HTTP 错误可直接切换一次。鉴权、配置、规则、输入超限与未分类失败一律禁止切换。
 */
final class AiReviewModelRouting {

  static final String POLICY_VERSION = "route-policy-v1";
  static final String ROUTE_PRIMARY = "primary";
  static final String ROUTE_FALLBACK = "fallback";
  static final String REASON_PRIMARY_SUCCEEDED = "primary_succeeded";
  static final String REASON_FALLBACK_AFTER_FAILURE = "fallback_after_failure";

  private AiReviewModelRouting() {}

  /**
   * 主组是否允许切换到备用模型。
   *
   * @param repairAttempted 主组是否已经执行过 repair；输出非法/空输出必须先行修复一轮。
   */
  static boolean canFallback(AgentRuntimeException failure, boolean repairAttempted) {
    if (failure == null) {
      return false;
    }
    return switch (failure.errorCode()) {
      case AgentRuntimeException.OUTPUT_INVALID, AgentRuntimeException.EMPTY_OUTPUT -> repairAttempted;
      case AgentRuntimeException.TIMEOUT,
           AgentRuntimeException.RATE_LIMITED,
           AgentRuntimeException.MODEL_UNAVAILABLE -> true;
      case AgentRuntimeException.MODEL_HTTP_ERROR -> failure.retryable();
      default -> false;
    };
  }
}
