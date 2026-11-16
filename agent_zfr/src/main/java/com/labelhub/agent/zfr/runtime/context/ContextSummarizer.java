package com.labelhub.agent.zfr.runtime.context;

import com.labelhub.agent.zfr.runtime.CancellationToken;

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

  /** 生成检查点文本；返回空白视为失败。 */
  String summarize(SummarizationInput input, CancellationToken cancellation);
}
