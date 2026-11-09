package com.labelhub.agent.zfr.runtime.llm;

import java.util.List;
import java.util.Objects;

/**
 * 一次模型调用的收集结果。
 *
 * @param content 收集到的内容
 * @param usage   token 用量，未报告时为 null
 * @param finish  本次生成的结束原因
 */
public record LlmCallResult(
    List<ContentBlock> content,
    TokenUsage usage,
    FinishReason finish
) {

  public LlmCallResult {
    Objects.requireNonNull(content, "content");
    Objects.requireNonNull(finish, "finish");

    content = List.copyOf(content);
  }
}
