package com.labelhub.agent.zfr.runtime.context;

/**
 * 请求前压缩的预算。
 *
 * @param contextWindowTokens 供应商允许的上下文窗口估算值
 * @param reservedOutputTokens 为模型输出预留的 token，不能压缩掉
 * @param triggerRatio        达到窗口的该比例即触发压缩
 */
public record ContextBudget(
    int contextWindowTokens,
    int reservedOutputTokens,
    double triggerRatio
) {

  public ContextBudget {
    if (contextWindowTokens <= 0) {
      throw new IllegalArgumentException("contextWindowTokens must be positive");
    }
    if (reservedOutputTokens < 0 || reservedOutputTokens >= contextWindowTokens) {
      throw new IllegalArgumentException("reservedOutputTokens must fit in the context window");
    }
    if (!(triggerRatio > 0) || triggerRatio > 1) {
      throw new IllegalArgumentException("triggerRatio must be in (0, 1]");
    }
  }

  /** 留给输入的空间。 */
  public int inputBudget() {
    return contextWindowTokens - reservedOutputTokens;
  }

  /** 触发压缩的输入 token 阈值。 */
  public int triggerTokens() {
    return (int) Math.floor(inputBudget() * triggerRatio);
  }

  /** 压缩后期望回到的输入 token。 */
  public int targetTokens() {
    return (int) Math.floor(inputBudget() * triggerRatio * 0.5);
  }
}
