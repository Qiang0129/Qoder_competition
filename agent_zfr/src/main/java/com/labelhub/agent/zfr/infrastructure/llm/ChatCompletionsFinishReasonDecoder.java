package com.labelhub.agent.zfr.infrastructure.llm;

import com.labelhub.agent.zfr.runtime.llm.FinishReason;
import com.labelhub.agent.zfr.runtime.llm.LlmFailure;
import java.util.Objects;

/**
 * 将 Chat Completions 的 finish_reason 转换为内部结束原因。
 * 只做类型转换，不负责发送 StreamChunk.Finish。
 */
public final class ChatCompletionsFinishReasonDecoder {

  public FinishReason decode(String value) {
    Objects.requireNonNull(value, "value");

    switch (value) {
      case "stop":
        return new FinishReason.Stop();

      case "tool_calls":
        return new FinishReason.ToolCalls();

      case "length":
        return new FinishReason.MaxTokens();

      case "content_filter":
        return new FinishReason.Error(new LlmFailure(
            "CONTENT_FILTER", "Model output was blocked by a content filter"
        ));

      // 旧式 function_call 不等于我们支持的 tool_calls 结构。
      case "function_call":
        return new FinishReason.Error(new LlmFailure(
            "UNSUPPORTED_FUNCTION_CALL", "Legacy function_call responses are not supported"
        ));

      // 不认识的结束原因不能当作正常结束。
      default:
        return new FinishReason.Error(new LlmFailure(
            "UNSUPPORTED_FINISH_REASON", "Unsupported finish_reason: " + value
        ));
    }
  }
}
