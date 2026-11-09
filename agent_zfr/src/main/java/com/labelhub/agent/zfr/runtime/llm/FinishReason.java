package com.labelhub.agent.zfr.runtime.llm;

import java.util.Objects;

/** 一次模型生成结束的原因。 */
public sealed interface FinishReason
    permits FinishReason.Stop,
            FinishReason.ToolCalls,
            FinishReason.MaxTokens,
            FinishReason.Aborted,
            FinishReason.Error {

  String kind();

  /** 模型正常结束生成。 */
  record Stop() implements FinishReason {

    @Override
    public String kind() {
      return "stop";
    }
  }

  /** 模型生成了工具调用，等待执行工具。 */
  record ToolCalls() implements FinishReason {

    @Override
    public String kind() {
      return "tool-calls";
    }
  }

  /** 达到模型输出 token 上限。 */
  record MaxTokens() implements FinishReason {

    @Override
    public String kind() {
      return "max-tokens";
    }
  }

  /** 本次模型调用被取消。 */
  record Aborted(LlmFailure failure) implements FinishReason {

    public Aborted {
      Objects.requireNonNull(failure, "failure");
    }

    @Override
    public String kind() {
      return "aborted";
    }
  }

  /** 本次模型调用失败。 */
  record Error(LlmFailure failure) implements FinishReason {

    public Error {
      Objects.requireNonNull(failure, "failure");
    }

    @Override
    public String kind() {
      return "error";
    }
  }
}
