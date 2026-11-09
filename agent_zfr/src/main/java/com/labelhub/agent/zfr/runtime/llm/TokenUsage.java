package com.labelhub.agent.zfr.runtime.llm;

/**
 * 一次模型调用的 token 用量。
 *
 * @param inputTokens      未缓存的输入 token
 * @param outputTokens     输出 token
 * @param totalTokens      总 token，服务方未提供可靠值时为 null
 * @param cacheReadTokens  缓存读取 token，未知时为 null
 * @param cacheWriteTokens 缓存写入 token，未知时为 null
 * @param reasoningTokens  思考 token，未知时为 null
 */
public record TokenUsage(
    long inputTokens,
    long outputTokens,
    Long totalTokens,
    Long cacheReadTokens,
    Long cacheWriteTokens,
    Long reasoningTokens
) {

  public TokenUsage {
    requireNonNegative(inputTokens, "inputTokens");
    requireNonNegative(outputTokens, "outputTokens");
    requireNonNegative(totalTokens, "totalTokens");
    requireNonNegative(cacheReadTokens, "cacheReadTokens");
    requireNonNegative(cacheWriteTokens, "cacheWriteTokens");
    requireNonNegative(reasoningTokens, "reasoningTokens");
  }

  public TokenUsage(long inputTokens, long outputTokens) {
    this(inputTokens, outputTokens, null, null, null, null);
  }

  /** 服务方给出的总 token，没有时用输入加输出估算。 */
  public long effectiveTotal() {
    return totalTokens != null ? totalTokens : inputTokens + outputTokens;
  }

  private static void requireNonNegative(Long value, String name) {
    if (value != null && value < 0) {
      throw new IllegalArgumentException(name + " must not be negative");
    }
  }
}
