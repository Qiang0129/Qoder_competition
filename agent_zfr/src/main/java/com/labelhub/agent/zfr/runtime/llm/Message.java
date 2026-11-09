package com.labelhub.agent.zfr.runtime.llm;

import java.util.List;
import java.util.Objects;

/**
 * 模型协议无关的消息。
 *
 * 与旧实现一致：内容块列表在构造时复制，避免调用方后续修改。
 */
public sealed interface Message
    permits Message.System,
            Message.Developer,
            Message.User,
            Message.Assistant,
            Message.ToolResult {

  String id();

  String role();

  List<ContentBlock> content();

  MessageSource source();

  /** 系统提示词。 */
  record System(
      String id,
      List<ContentBlock> content,
      MessageSource.SystemPrompt source
  ) implements Message {

    public System {
      content = snapshot(id, content, source);
    }

    @Override
    public String role() {
      return "system";
    }
  }

  /** 应用提供的开发者指令或运行规则。 */
  record Developer(
      String id,
      List<ContentBlock> content,
      MessageSource source
  ) implements Message {

    public Developer {
      content = snapshot(id, content, source);
    }

    @Override
    public String role() {
      return "developer";
    }
  }

  /** 用户输入或以用户角色提供的上下文。 */
  record User(
      String id,
      List<ContentBlock> content,
      MessageSource source
  ) implements Message {

    public User {
      content = snapshot(id, content, source);
    }

    @Override
    public String role() {
      return "user";
    }
  }

  /** 模型输出，可以同时包含文本和工具调用。 */
  record Assistant(
      String id,
      List<ContentBlock> content,
      MessageSource.Model source
  ) implements Message {

    public Assistant {
      content = snapshot(id, content, source);
    }

    @Override
    public String role() {
      return "assistant";
    }
  }

  /** 一次工具调用的执行结果。 */
  record ToolResult(
      String id,
      List<ContentBlock> content,
      MessageSource.Tool source,
      String toolCallId,
      boolean isError
  ) implements Message {

    public ToolResult {
      content = snapshot(id, content, source);
      Objects.requireNonNull(toolCallId, "toolCallId");

      if (toolCallId.isBlank()) {
        throw new IllegalArgumentException("toolCallId must not be blank");
      }
    }

    @Override
    public String role() {
      return "tool";
    }
  }

  private static List<ContentBlock> snapshot(
      String id,
      List<ContentBlock> content,
      MessageSource source
  ) {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(content, "content");
    Objects.requireNonNull(source, "source");

    if (id.isBlank()) {
      throw new IllegalArgumentException("id must not be blank");
    }

    return List.copyOf(content);
  }
}
