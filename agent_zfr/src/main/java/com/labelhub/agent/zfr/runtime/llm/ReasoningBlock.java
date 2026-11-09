package com.labelhub.agent.zfr.runtime.llm;

import java.util.Objects;

/** 模型接口公开返回的思考内容，与最终回答分开保存。 */
public record ReasoningBlock(String text) implements ContentBlock {

  public ReasoningBlock {
    Objects.requireNonNull(text, "text");
  }

  @Override
  public String type() {
    return "reasoning";
  }
}
