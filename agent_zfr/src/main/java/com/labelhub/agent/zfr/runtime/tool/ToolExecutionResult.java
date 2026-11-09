package com.labelhub.agent.zfr.runtime.tool;

import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import java.util.List;
import java.util.Objects;

/**
 * 工具执行后提供给 Loop 的结果。
 */
public record ToolExecutionResult(
    List<ContentBlock> content,
    boolean isError,
    String errorCode,
    List<Message.User> additionalContexts,
    boolean concludesTurn
) {

  public ToolExecutionResult {
    Objects.requireNonNull(content, "content");
    Objects.requireNonNull(additionalContexts, "additionalContexts");

    if (isError) {
      Objects.requireNonNull(errorCode, "errorCode");

      if (errorCode.isBlank()) {
        throw new IllegalArgumentException("errorCode must not be blank");
      }

      if (concludesTurn) {
        throw new IllegalArgumentException("A failed tool cannot conclude the turn");
      }
    } else if (errorCode != null) {
      throw new IllegalArgumentException("A successful tool must not carry an errorCode");
    }

    content = List.copyOf(content);
    additionalContexts = List.copyOf(additionalContexts);
  }

  /** 创建普通成功结果。 */
  public static ToolExecutionResult success(List<ContentBlock> content) {
    return new ToolExecutionResult(content, false, null, List.of(), false);
  }

  /** 创建普通失败结果。 */
  public static ToolExecutionResult failure(String code, String message) {
    return new ToolExecutionResult(
        List.of(new TextBlock(message)), true, code, List.of(), false
    );
  }
}
