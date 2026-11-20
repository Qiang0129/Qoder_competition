package com.labelhub.agent.zfr.infrastructure.session;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.LlmFailure;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.ReasoningBlock;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.TokenUsage;
import com.labelhub.agent.zfr.runtime.llm.TokenUsageTotals;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.session.SessionEvent;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.TurnEndReason;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话事件的 JSON 编解码。
 *
 * 事件类型单独存列，payload 只保存类型对应的字段，避免同一信息存两份。
 * 编解码必须成对演进：新增事件类型时两边同时补齐，否则恢复会失败。
 */
public final class SessionEventCodec {

  private final ObjectMapper objectMapper;

  public SessionEventCodec(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  /** 事件数据序列化为 JSON 文本。 */
  public String encode(SessionEventData data) {
    ObjectNode node = objectMapper.createObjectNode();

    if (data instanceof SessionEventData.SubagentNotice event) {
      node = objectMapper.valueToTree(event);
    } else if (data instanceof SessionEventData.SubagentTask event) {
      node = objectMapper.valueToTree(event);
    } else if (data instanceof SessionEventData.TurnStart event) {
      node.put("turn", event.turn());
    } else if (data instanceof SessionEventData.TurnEnd event) {
      node.put("turn", event.turn());
      node.set("reason", writeReason(event.reason()));
    } else if (data instanceof SessionEventData.StepStart event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
    } else if (data instanceof SessionEventData.StepEnd event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
    } else if (data instanceof SessionEventData.ModelRequestError event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
      node.put("attempt", event.attempt());
      node.set("failure", writeFailure(event.failure()));
    } else if (data instanceof SessionEventData.ModelUsage event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
      node.put("purpose", event.purpose());
      node.put("model", event.model());
      node.set("usage", writeUsage(event.usage()));
    } else if (data instanceof SessionEventData.SubagentUsage event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
      node.put("profileId", event.profileId());
      node.put("childSessionId", event.childSessionId());
      node.put("status", event.status());
      node.set("totals", writeTotals(event.totals()));
    } else if (data instanceof SessionEventData.ContextCompaction event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
      node.put("beforeTokens", event.beforeTokens());
      node.put("afterTokens", event.afterTokens());
      node.put("droppedEvents", event.droppedEvents());
      node.put("canRetry", event.canRetry());
    } else if (data instanceof SessionEventData.SystemMessage event) {
      node.set("message", writeMessage(event.message()));
    } else if (data instanceof SessionEventData.DeveloperMessage event) {
      node.set("message", writeMessage(event.message()));
    } else if (data instanceof SessionEventData.UserMessage event) {
      node.set("message", writeMessage(event.message()));
    } else if (data instanceof SessionEventData.AssistantMessage event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
      node.put("interrupted", event.interrupted());
      node.set("message", writeMessage(event.message()));
    } else if (data instanceof SessionEventData.ToolCall event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
      node.set("call", writeCall(event.call()));
    } else if (data instanceof SessionEventData.ToolResult event) {
      node.put("turn", event.turn());
      node.put("step", event.step());
      node.set("message", writeMessage(event.message()));
    } else if (data instanceof SessionEventData.InboxQueued event) {
      node.set("message", writeMessage(event.message()));
    } else if (data instanceof SessionEventData.InboxSettled event) {
      node.put("messageId", event.messageId());
      node.put("claimed", event.claimed());
    } else {
      throw new IllegalStateException("Unsupported session event: " + data.getClass().getName());
    }

    return writeString(node);
  }

  /** 按事件类型还原事件数据。 */
  public SessionEventData decode(String type, String payload) {
    JsonNode node = readTree(payload);

    if ("subagent/notice".equals(type)) return objectMapper.convertValue(node, SessionEventData.SubagentNotice.class);
    if ("subagent/task".equals(type)) {
      return objectMapper.convertValue(node, SessionEventData.SubagentTask.class);
    }
    if ("turn/start".equals(type)) {
      return new SessionEventData.TurnStart(longValue(node, "turn"));
    }
    if ("turn/end".equals(type)) {
      return new SessionEventData.TurnEnd(
          longValue(node, "turn"),
          readReason(requireObject(node, "reason"))
      );
    }
    if ("step/start".equals(type)) {
      return new SessionEventData.StepStart(longValue(node, "turn"), longValue(node, "step"));
    }
    if ("step/end".equals(type)) {
      return new SessionEventData.StepEnd(longValue(node, "turn"), longValue(node, "step"));
    }
    if ("model/request-error".equals(type)) {
      return new SessionEventData.ModelRequestError(
          longValue(node, "turn"),
          longValue(node, "step"),
          intValue(node, "attempt"),
          readFailure(requireObject(node, "failure"))
      );
    }
    if ("model/usage".equals(type)) {
      return new SessionEventData.ModelUsage(
          longValue(node, "turn"),
          longValue(node, "step"),
          text(node, "purpose"),
          text(node, "model"),
          readUsage(requireObject(node, "usage"))
      );
    }
    if ("subagent/usage".equals(type)) {
      return new SessionEventData.SubagentUsage(
          longValue(node, "turn"),
          longValue(node, "step"),
          text(node, "profileId"),
          text(node, "childSessionId"),
          text(node, "status"),
          readTotals(requireObject(node, "totals"))
      );
    }
    if ("context/compaction".equals(type)) {
      return new SessionEventData.ContextCompaction(
          longValue(node, "turn"),
          longValue(node, "step"),
          intValue(node, "beforeTokens"),
          intValue(node, "afterTokens"),
          intValue(node, "droppedEvents"),
          booleanValue(node, "canRetry")
      );
    }
    if ("system/message".equals(type)) {
      return new SessionEventData.SystemMessage(
          requireSystemMessage(readMessage(requireObject(node, "message")))
      );
    }
    if ("developer/message".equals(type)) {
      return new SessionEventData.DeveloperMessage(
          requireMessage(readMessage(requireObject(node, "message")), Message.Developer.class)
      );
    }
    if ("user/message".equals(type)) {
      return new SessionEventData.UserMessage(
          requireMessage(readMessage(requireObject(node, "message")), Message.User.class)
      );
    }
    if ("assistant/message".equals(type)) {
      return new SessionEventData.AssistantMessage(
          longValue(node, "turn"),
          longValue(node, "step"),
          requireMessage(readMessage(requireObject(node, "message")), Message.Assistant.class),
          booleanValue(node, "interrupted")
      );
    }
    if ("tool/call".equals(type)) {
      return new SessionEventData.ToolCall(
          longValue(node, "turn"),
          longValue(node, "step"),
          readCall(requireObject(node, "call"))
      );
    }
    if ("tool/result".equals(type)) {
      return new SessionEventData.ToolResult(
          longValue(node, "turn"),
          longValue(node, "step"),
          requireMessage(readMessage(requireObject(node, "message")), Message.ToolResult.class)
      );
    }
    if ("inbox/queued".equals(type)) {
      return new SessionEventData.InboxQueued(
          requireMessage(readMessage(requireObject(node, "message")), Message.User.class)
      );
    }
    if ("inbox/settled".equals(type)) {
      return new SessionEventData.InboxSettled(
          text(node, "messageId"),
          booleanValue(node, "claimed")
      );
    }

    throw new IllegalStateException("Unknown session event type: " + type);
  }

  /** 读取整条事件：seq 与时间来自存储列，payload 只保留数据本身。 */
  public SessionEvent readEvent(int seq, String type, String payload, Instant createdAt) {
    return new SessionEvent(seq, createdAt, decode(type, payload));
  }

  /** 裁剪映射序列化为 JSON 对象：{@code {"12":"替换文本"}}。 */
  public String encodePruned(Map<Integer, String> pruned) {
    ObjectNode node = objectMapper.createObjectNode();

    for (Map.Entry<Integer, String> entry : pruned.entrySet()) {
      node.put(Integer.toString(entry.getKey()), entry.getValue());
    }

    return writeString(node);
  }

  /** 读取裁剪映射；空文本或非法内容视为没有裁剪。 */
  public Map<Integer, String> decodePruned(String json) {
    Map<Integer, String> pruned = new LinkedHashMap<>();

    if (json == null || json.isBlank()) {
      return pruned;
    }

    JsonNode node = readTree(json);

    if (!node.isObject()) {
      return pruned;
    }

    node.fields().forEachRemaining(entry -> {
      try {
        pruned.put(Integer.parseInt(entry.getKey()), entry.getValue().asText());
      } catch (NumberFormatException ignored) {
        // 非数字键不是合法裁剪记录，直接跳过。
      }
    });

    return pruned;
  }

  private ObjectNode writeMessage(Message message) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("kind", message.role());
    node.put("id", message.id());
    ArrayNode content = node.putArray("content");

    for (ContentBlock block : message.content()) {
      content.add(writeBlock(block));
    }

    node.set("source", writeSource(message.source()));

    if (message instanceof Message.ToolResult toolResult) {
      node.put("toolCallId", toolResult.toolCallId());
      node.put("isError", toolResult.isError());
    }

    return node;
  }

  private ObjectNode writeBlock(ContentBlock block) {
    ObjectNode node = objectMapper.createObjectNode();

    if (block instanceof TextBlock text) {
      node.put("type", "text");
      node.put("text", text.text());
    } else if (block instanceof ReasoningBlock reasoning) {
      node.put("type", "reasoning");
      node.put("text", reasoning.text());
    } else if (block instanceof ToolCallBlock call) {
      node.put("type", "tool-call");
      node.put("id", call.id());
      node.put("name", call.name());
      node.put("arguments", call.arguments());
    } else {
      throw new IllegalStateException("Unsupported content block: " + block.getClass().getName());
    }

    return node;
  }

  private ObjectNode writeSource(MessageSource source) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("kind", source.kind());

    if (source instanceof MessageSource.Model model) {
      node.put("provider", model.provider());
      node.put("model", model.model());
    } else if (source instanceof MessageSource.Tool tool) {
      node.put("name", tool.name());
    }

    return node;
  }

  private ObjectNode writeCall(ToolCallBlock call) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("id", call.id());
    node.put("name", call.name());
    node.put("arguments", call.arguments());
    return node;
  }

  private ObjectNode writeReason(TurnEndReason reason) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("kind", reason.kind());

    if (reason instanceof TurnEndReason.Aborted aborted) {
      node.put("cause", aborted.cause().name());
      node.put("detail", aborted.detail());
    } else if (reason instanceof TurnEndReason.Error error) {
      node.put("code", error.code());
      node.put("message", error.message());
    } else if (reason instanceof TurnEndReason.Interrupted interrupted) {
      node.put("detail", interrupted.detail());
    }

    return node;
  }

  /** 用量信息不存一份额外的重复字段：未知量保持缺省，不写成 0。 */
  private ObjectNode writeUsage(TokenUsage usage) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("inputTokens", usage.inputTokens());
    node.put("outputTokens", usage.outputTokens());

    if (usage.totalTokens() != null) {
      node.put("totalTokens", usage.totalTokens());
    }
    if (usage.cacheReadTokens() != null) {
      node.put("cacheReadTokens", usage.cacheReadTokens());
    }
    if (usage.cacheWriteTokens() != null) {
      node.put("cacheWriteTokens", usage.cacheWriteTokens());
    }
    if (usage.reasoningTokens() != null) {
      node.put("reasoningTokens", usage.reasoningTokens());
    }

    return node;
  }

  private TokenUsage readUsage(JsonNode node) {
    return new TokenUsage(
        longValue(node, "inputTokens"),
        longValue(node, "outputTokens"),
        optionalLong(node, "totalTokens"),
        optionalLong(node, "cacheReadTokens"),
        optionalLong(node, "cacheWriteTokens"),
        optionalLong(node, "reasoningTokens")
    );
  }

  private ObjectNode writeTotals(TokenUsageTotals totals) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("calls", totals.calls());
    node.put("reportedCalls", totals.reportedCalls());
    node.put("inputTokens", totals.inputTokens());
    node.put("outputTokens", totals.outputTokens());
    node.put("totalTokens", totals.totalTokens());
    node.put("cacheReportedCalls", totals.cacheReportedCalls());
    node.put("legacyUntracked", totals.legacyUntracked());

    if (totals.cacheReadTokens() != null) {
      node.put("cacheReadTokens", totals.cacheReadTokens());
    }
    if (totals.cacheWriteTokens() != null) {
      node.put("cacheWriteTokens", totals.cacheWriteTokens());
    }
    if (totals.reasoningTokens() != null) {
      node.put("reasoningTokens", totals.reasoningTokens());
    }

    return node;
  }

  private TokenUsageTotals readTotals(JsonNode node) {
    return new TokenUsageTotals(
        intValue(node, "calls"),
        intValue(node, "reportedCalls"),
        longValue(node, "inputTokens"),
        longValue(node, "outputTokens"),
        longValue(node, "totalTokens"),
        optionalLong(node, "cacheReadTokens"),
        optionalLong(node, "cacheWriteTokens"),
        optionalLong(node, "reasoningTokens"),
        intValue(node, "cacheReportedCalls"),
        booleanValue(node, "legacyUntracked")
    );
  }

  private ObjectNode writeFailure(LlmFailure failure) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("code", failure.code());
    node.put("message", failure.message());

    if (failure.status() != null) {
      node.put("status", failure.status());
    }
    if (failure.providerRetryAfterMs() != null) {
      node.put("retryAfterMs", failure.providerRetryAfterMs());
    }
    if (failure.requestId() != null) {
      node.put("requestId", failure.requestId());
    }

    return node;
  }

  private Message readMessage(JsonNode node) {
    String kind = text(node, "kind");
    String id = text(node, "id");
    List<ContentBlock> content = readContent(node.get("content"));
    MessageSource source = readSource(requireObject(node, "source"));

    if ("system".equals(kind)) {
      return new Message.System(id, content, requireSystemSource(source));
    }
    if ("developer".equals(kind)) {
      return new Message.Developer(id, content, source);
    }
    if ("user".equals(kind)) {
      return new Message.User(id, content, source);
    }
    if ("assistant".equals(kind)) {
      return new Message.Assistant(id, content, requireModelSource(source));
    }
    if ("tool".equals(kind)) {
      return new Message.ToolResult(
          id,
          content,
          requireToolSource(source),
          text(node, "toolCallId"),
          booleanValue(node, "isError")
      );
    }

    throw new IllegalStateException("Unknown message kind: " + kind);
  }

  private List<ContentBlock> readContent(JsonNode node) {
    List<ContentBlock> blocks = new ArrayList<>();

    if (node == null || !node.isArray()) {
      return blocks;
    }

    for (JsonNode item : node) {
      String type = text(item, "type");

      if ("text".equals(type)) {
        blocks.add(new TextBlock(text(item, "text")));
      } else if ("reasoning".equals(type)) {
        blocks.add(new ReasoningBlock(text(item, "text")));
      } else if ("tool-call".equals(type)) {
        blocks.add(new ToolCallBlock(
            text(item, "id"),
            text(item, "name"),
            text(item, "arguments")
        ));
      } else {
        throw new IllegalStateException("Unknown content block type: " + type);
      }
    }

    return blocks;
  }

  private MessageSource readSource(JsonNode node) {
    String kind = text(node, "kind");

    if ("user".equals(kind)) {
      return new MessageSource.User();
    }
    if ("model".equals(kind)) {
      return new MessageSource.Model(text(node, "provider"), text(node, "model"));
    }
    if ("tool".equals(kind)) {
      return new MessageSource.Tool(text(node, "name"));
    }
    if ("system-prompt".equals(kind)) {
      return new MessageSource.SystemPrompt();
    }

    throw new IllegalStateException("Unknown message source: " + kind);
  }

  private ToolCallBlock readCall(JsonNode node) {
    return new ToolCallBlock(text(node, "id"), text(node, "name"), text(node, "arguments"));
  }

  private TurnEndReason readReason(JsonNode node) {
    String kind = text(node, "kind");

    if ("completed".equals(kind)) {
      return new TurnEndReason.Completed();
    }
    if ("max-tokens".equals(kind)) {
      return new TurnEndReason.MaxTokens();
    }
    if ("aborted".equals(kind)) {
      return new TurnEndReason.Aborted(
          TurnEndReason.CancelCause.valueOf(text(node, "cause")),
          text(node, "detail")
      );
    }
    if ("error".equals(kind)) {
      return new TurnEndReason.Error(text(node, "code"), text(node, "message"));
    }
    if ("interrupted".equals(kind)) {
      return new TurnEndReason.Interrupted(text(node, "detail"));
    }

    throw new IllegalStateException("Unknown turn end reason: " + kind);
  }

  private LlmFailure readFailure(JsonNode node) {
    return new LlmFailure(
        text(node, "code"),
        text(node, "message"),
        optionalInt(node, "status"),
        optionalLong(node, "retryAfterMs"),
        optionalText(node, "requestId")
    );
  }

  private static MessageSource.SystemPrompt requireSystemSource(MessageSource source) {
    if (source instanceof MessageSource.SystemPrompt prompt) {
      return prompt;
    }
    throw new IllegalStateException("system message must use the system-prompt source");
  }

  private static MessageSource.Model requireModelSource(MessageSource source) {
    if (source instanceof MessageSource.Model model) {
      return model;
    }
    throw new IllegalStateException("assistant message must use the model source");
  }

  private static MessageSource.Tool requireToolSource(MessageSource source) {
    if (source instanceof MessageSource.Tool tool) {
      return tool;
    }
    throw new IllegalStateException("tool result must use the tool source");
  }

  private static Message.System requireSystemMessage(Message message) {
    if (message instanceof Message.System system) {
      return system;
    }
    throw new IllegalStateException("expected a system message");
  }

  private static <T extends Message> T requireMessage(Message message, Class<T> type) {
    if (type.isInstance(message)) {
      return type.cast(message);
    }
    throw new IllegalStateException("expected " + type.getSimpleName() + " but was "
        + message.getClass().getSimpleName());
  }

  private String writeString(JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Failed to serialize session event", failure);
    }
  }

  private JsonNode readTree(String payload) {
    try {
      return objectMapper.readTree(payload);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Failed to parse session event payload", failure);
    }
  }

  private static JsonNode requireObject(JsonNode node, String field) {
    JsonNode value = node.get(field);

    if (value == null || !value.isObject()) {
      throw new IllegalStateException("Missing object field: " + field);
    }

    return value;
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.get(field);

    if (value == null || !value.isTextual()) {
      throw new IllegalStateException("Missing text field: " + field);
    }

    return value.asText();
  }

  private static String optionalText(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? null : value.asText();
  }

  private static long longValue(JsonNode node, String field) {
    JsonNode value = node.get(field);

    if (value == null || !value.canConvertToLong()) {
      throw new IllegalStateException("Missing number field: " + field);
    }

    return value.asLong();
  }

  private static int intValue(JsonNode node, String field) {
    JsonNode value = node.get(field);

    if (value == null || !value.canConvertToInt()) {
      throw new IllegalStateException("Missing number field: " + field);
    }

    return value.asInt();
  }

  private static Integer optionalInt(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? null : value.asInt();
  }

  private static Long optionalLong(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value == null || value.isNull() ? null : value.asLong();
  }

  private static boolean booleanValue(JsonNode node, String field) {
    JsonNode value = node.get(field);

    if (value == null || !value.isBoolean()) {
      throw new IllegalStateException("Missing boolean field: " + field);
    }

    return value.asBoolean();
  }
}
