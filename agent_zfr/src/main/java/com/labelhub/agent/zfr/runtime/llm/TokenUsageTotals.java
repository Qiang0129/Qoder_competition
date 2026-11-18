package com.labelhub.agent.zfr.runtime.llm;

/**
 * 已报告用量的汇总值。
 *
 * 缺失的调用不会补成零：{@code calls} 记录发生过的调用数，
 * {@code reportedCalls} 记录真正带回用量的调用数，二者不等时由
 * {@code legacyUntracked} 标记「这段历史只有部分可统计」。
 *
 * 缓存读写属于输入成本，但单独列出；推理 token 属于输出的子集，只单列不加总。
 */
public record TokenUsageTotals(
    int calls,
    int reportedCalls,
    long inputTokens,
    long outputTokens,
    long totalTokens,
    Long cacheReadTokens,
    Long cacheWriteTokens,
    Long reasoningTokens,
    int cacheReportedCalls,
    boolean legacyUntracked
) {

  public static final TokenUsageTotals EMPTY =
      new TokenUsageTotals(0, 0, 0L, 0L, 0L, null, null, null, 0, false);

  public TokenUsageTotals {
    if (calls < 0 || reportedCalls < 0 || reportedCalls > calls
        || cacheReportedCalls < 0 || cacheReportedCalls > reportedCalls
        || inputTokens < 0 || outputTokens < 0 || totalTokens < 0) {
      throw new IllegalArgumentException("Invalid token usage totals");
    }
  }

  /** 是否至少有一次调用带回了用量。 */
  public boolean tracked() {
    return reportedCalls > 0;
  }

  /** 累加另一段用量；缓存与推理字段保持「未知」语义，不被零填充。 */
  public TokenUsageTotals merge(TokenUsageTotals other) {
    if (other == null) {
      return this;
    }

    long input = Math.addExact(inputTokens, other.inputTokens);
    long output = Math.addExact(outputTokens, other.outputTokens);

    return new TokenUsageTotals(
        Math.addExact(calls, other.calls),
        Math.addExact(reportedCalls, other.reportedCalls),
        input,
        output,
        Math.addExact(input, output),
        addNullable(cacheReadTokens, other.cacheReadTokens),
        addNullable(cacheWriteTokens, other.cacheWriteTokens),
        addNullable(reasoningTokens, other.reasoningTokens),
        Math.addExact(cacheReportedCalls, other.cacheReportedCalls),
        legacyUntracked || other.legacyUntracked
    );
  }

  /** 把一次调用的用量折算成累计值；输入包含缓存读写，与页面展示口径一致。 */
  public static TokenUsageTotals of(TokenUsage usage) {
    if (usage == null) {
      return EMPTY;
    }

    long cacheRead = usage.cacheReadTokens() == null ? 0L : usage.cacheReadTokens();
    long cacheWrite = usage.cacheWriteTokens() == null ? 0L : usage.cacheWriteTokens();
    long input = Math.addExact(usage.inputTokens(), Math.addExact(cacheRead, cacheWrite));
    long output = usage.outputTokens();

    return new TokenUsageTotals(
        1,
        1,
        input,
        output,
        Math.addExact(input, output),
        usage.cacheReadTokens(),
        usage.cacheWriteTokens(),
        usage.reasoningTokens(),
        usage.cacheReadTokens() == null ? 0 : 1,
        false
    );
  }

  private static Long addNullable(Long left, Long right) {
    if (right == null) {
      return left;
    }

    return Math.addExact(left == null ? 0L : left, right);
  }
}
