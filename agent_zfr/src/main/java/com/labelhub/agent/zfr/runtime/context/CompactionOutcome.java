package com.labelhub.agent.zfr.runtime.context;

/**
 * 一次上下文压缩的结果。
 *
 * @param canRetry    压缩后是否值得重发模型请求
 * @param beforeTokens 压缩前估算
 * @param afterTokens  压缩后估算
 * @param droppedEvents 被摘要替换的事件数量
 */
public record CompactionOutcome(
    boolean canRetry,
    int beforeTokens,
    int afterTokens,
    int droppedEvents
) {

  public static CompactionOutcome notNeeded(int tokens) {
    return new CompactionOutcome(false, tokens, tokens, 0);
  }
}
