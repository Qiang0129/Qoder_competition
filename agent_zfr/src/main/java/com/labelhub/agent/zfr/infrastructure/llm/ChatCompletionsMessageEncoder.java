package com.labelhub.agent.zfr.infrastructure.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.ReasoningBlock;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import java.util.Objects;

/**
 * 将内部消息转换为 Chat Completions 消息 JSON。
 */
public final class ChatCompletionsMessageEncoder {

  private final ObjectMapper objectMapper;

  /**
   * 是否回传 reasoning_content。
   * 这是部分兼容服务的扩展字段，不是通用标准字段。
   */
  private final boolean replayReasoning;

  public ChatCompletionsMessageEncoder(ObjectMapper objectMapper, boolean replayReasoning) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.replayReasoning = replayReasoning;
  }

  public ObjectNode encode(Message message) {
    Objects.requireNonNull(message, "message");

    ObjectNode encoded = objectMapper.createObjectNode();
    encoded.put("role", message.role());

    StringBuilder text = new StringBuilder();
    StringBuilder reasoning = new StringBuilder();
    ArrayNode toolCalls = objectMapper.createArrayNode();

    for (ContentBlock block : message.content()) {
      if (block instanceof TextBlock part) {
        text.append(part.text());

      } else if (block instanceof ReasoningBlock part) {
        if (!(message instanceof Message.Assistant)) {
          throw new IllegalArgumentException("Reasoning blocks require an assistant message");
        }

        reasoning.append(part.text());

      } else if (block instanceof ToolCallBlock call) {
        if (!(message instanceof Message.Assistant)) {
          throw new IllegalArgumentException("Tool calls require an assistant message");
        }

        toolCalls.add(encodeToolCall(call));

      } else {
        throw new IllegalArgumentException("Unsupported content block: " + block.type());
      }
    }

    String content = text.toString();

    if (message instanceof Message.ToolResult result) {
      encoded.put("tool_call_id", result.toolCallId());

      // 标准工具消息没有 isError 字段，在内容中明确标记失败。
      if (result.isError()) {
        content = "[Tool error]\n" + content;
      }
    }

    if (message instanceof Message.Assistant && !toolCalls.isEmpty() && content.isEmpty()) {
      // 只有工具调用、没有普通文本的助手消息。
      encoded.putNull("content");
    } else {
      encoded.put("content", content);
    }

    if (!toolCalls.isEmpty()) {
      encoded.set("tool_calls", toolCalls);
    }

    if (message instanceof Message.Assistant && replayReasoning && !reasoning.isEmpty()) {
      encoded.put("reasoning_content", reasoning.toString());
    }

    return encoded;
  }

  private ObjectNode encodeToolCall(ToolCallBlock call) {
    ObjectNode encoded = objectMapper.createObjectNode();
    encoded.put("id", call.id());
    encoded.put("type", "function");

    ObjectNode function = encoded.putObject("function");
    function.put("name", call.name());

    // 这里需要 JSON 字符串，而不是解析后的 JSON 对象。
    function.put("arguments", call.arguments());

    return encoded;
  }
}
