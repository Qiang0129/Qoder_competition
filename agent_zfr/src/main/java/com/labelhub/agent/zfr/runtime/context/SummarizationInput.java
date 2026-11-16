package com.labelhub.agent.zfr.runtime.context;

import java.util.Objects;

/**
 * 一次上下文摘要的输入。
 *
 * 这里刻意传「已经拍平的对话记录」而不是原始模型消息：
 * 被压缩区域可能包含工具调用与工具结果，直接回放需要保持严格配对，
 * 裁剪时会破坏协议；摘要只需要文本事实，拍平后不存在配对问题。
 *
 * @param transcript 按时间顺序整理的待压缩记录
 */
public record SummarizationInput(String transcript) {

  public SummarizationInput {
    Objects.requireNonNull(transcript, "transcript");

    if (transcript.isBlank()) {
      throw new IllegalArgumentException("transcript must not be blank");
    }
  }
}
