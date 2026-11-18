package com.labelhub.agent.zfr.runtime.context;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.TokenUsage;

/**
 * 上下文摘要端口。
 *
 * 实现方只负责把输入整理成检查点文本，不修改会话日志：
 * 是否接受摘要、替换哪一段，由 {@link ContextCompactor} 与 {@link SessionLog} 决定。
 *
 * 约定失败时抛 RuntimeException（取消除外）：调用方据此回退到确定性摘要，
 * 保证压缩失败不会让本轮对话无法继续。
 */
@FunctionalInterface
public interface ContextSummarizer {

  /** 生成检查点；文本为空白视为失败。 */
  SummaryOutput summarize(SummarizationInput input, CancellationToken cancellation);

  /**
   * 一次摘要调用的结果。
   *
   * 摘要本身也消耗 token：把模型名与用量一起带回来，调用方才能写进会话用量事件。
   * 用量缺失（网关未开 include_usage）时 usage 为 null，不补零。
   *
   * @param text  检查点正文
   * @param model 实际使用的模型名
   * @param usage 本次调用的 token 用量，未知时为 null
   */
  record SummaryOutput(String text, String model, TokenUsage usage) {
  }
}
