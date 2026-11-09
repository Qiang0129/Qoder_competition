package com.labelhub.agent.zfr.infrastructure.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.runtime.llm.GenerateOptions;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import java.util.Objects;

/**
 * 将一次内部模型请求转换为 Chat Completions 请求 JSON，不负责发送 HTTP 请求。
 */
public final class ChatCompletionsRequestEncoder {

  private final ObjectMapper objectMapper;
  private final ChatCompletionsMessageEncoder messageEncoder;

  /** 按服务端协议明确选择，不根据模型名称猜测。 */
  private final String maxTokensField;

  /** 部分兼容服务不支持流式 usage 配置，可以关闭。 */
  private final boolean includeUsage;

  public ChatCompletionsRequestEncoder(
      ObjectMapper objectMapper,
      ChatCompletionsMessageEncoder messageEncoder,
      String maxTokensField,
      boolean includeUsage
  ) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.messageEncoder = Objects.requireNonNull(messageEncoder, "messageEncoder");
    Objects.requireNonNull(maxTokensField, "maxTokensField");

    if (!"max_tokens".equals(maxTokensField)
        && !"max_completion_tokens".equals(maxTokensField)) {
      throw new IllegalArgumentException(
          "maxTokensField must be max_tokens or max_completion_tokens"
      );
    }

    this.maxTokensField = maxTokensField;
    this.includeUsage = includeUsage;
  }

  public ObjectNode encode(GenerateOptions request) {
    Objects.requireNonNull(request, "request");

    if (request.messages().isEmpty()) {
      throw new IllegalArgumentException("messages must not be empty");
    }

    ObjectNode body = objectMapper.createObjectNode();
    body.put("model", request.model());
    body.put("stream", true);

    ArrayNode messages = body.putArray("messages");
    for (Message message : request.messages()) {
      messages.add(messageEncoder.encode(message));
    }

    if (!request.tools().isEmpty()) {
      ArrayNode tools = body.putArray("tools");
      for (ToolSchema schema : request.tools()) {
        tools.add(encodeToolSchema(schema));
      }
    }

    // 未配置的可选参数不发送，避免覆盖服务端默认值。
    if (request.reasoningEffort() != null) {
      body.put("reasoning_effort", request.reasoningEffort());
    }
    if (request.temperature() != null) {
      body.put("temperature", request.temperature());
    }
    if (request.maxTokens() != null) {
      body.put(maxTokensField, request.maxTokens());
    }
    if (!request.stop().isEmpty()) {
      ArrayNode stop = body.putArray("stop");
      for (String value : request.stop()) {
        stop.add(value);
      }
    }

    if (includeUsage) {
      body.putObject("stream_options").put("include_usage", true);
    }

    // provider、sessionId 等内部信息不属于请求协议，不写入 body。
    return body;
  }

  private ObjectNode encodeToolSchema(ToolSchema schema) {
    ObjectNode tool = objectMapper.createObjectNode();
    tool.put("type", "function");

    ObjectNode function = tool.putObject("function");
    function.put("name", schema.name());
    function.put("description", schema.description());
    function.set("parameters", schema.parameters());

    return tool;
  }
}
