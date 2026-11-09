package com.labelhub.agent.zfr.runtime.session;

import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 一个会话的事件日志。
 *
 * 事件只能追加，模型消息从事件快照中派生。压缩不删除历史事件，只记录
 * 「可见起点」和「工具结果裁剪」，因此审计仍能看到完整过程。
 *
 * 与参考实现相比，这里用于单轮标注助手会话，因此不做落盘存储，也把摘要简化成
 * 确定性文本（不额外调用模型），但保留了同样的边界约束：摘要只能落在步骤结束时，
 * 不会切断助手工具调用与工具结果的配对。
 */
public final class SessionLog {

  private final String sessionId;

  private final List<SessionEvent> events = new ArrayList<>();

  /** 可见起点下标，之前的事件已被摘要替换。 */
  private int visibleFromIndex;

  /** 压缩摘要文本，null 表示没有压缩过。 */
  private String compactionSummary;

  /** 被裁剪的工具结果内容，key 为事件下标。 */
  private final Map<Integer, String> prunedToolResults = new HashMap<>();

  public SessionLog(String sessionId) {
    Objects.requireNonNull(sessionId, "sessionId");

    if (sessionId.isBlank()) {
      throw new IllegalArgumentException("sessionId must not be blank");
    }

    this.sessionId = sessionId;
  }

  public String sessionId() {
    return sessionId;
  }

  /** 追加一条事件，序号由日志统一分配。 */
  public synchronized SessionEvent append(SessionEventData data) {
    Objects.requireNonNull(data, "data");

    SessionEvent event = new SessionEvent(events.size(), Instant.now(), data);
    events.add(event);
    return event;
  }

  /** 返回调用时刻的只读事件快照。 */
  public synchronized List<SessionEvent> events() {
    return List.copyOf(events);
  }

  /** 当前事件数量。 */
  public synchronized int size() {
    return events.size();
  }

  /** 单轮内存会话没有落盘风险，保留该检查以对齐参考实现的调用顺序。 */
  public synchronized void assertWritable() {
    // 无持久化，始终可写。
  }

  /** 最近一个步骤结束事件的下标，没有时返回 -1。 */
  public synchronized int lastStepEndIndex() {
    for (int index = events.size() - 1; index >= 0; index--) {
      if (events.get(index).data() instanceof SessionEventData.StepEnd) {
        return index;
      }
    }
    return -1;
  }

  /** 当前可见事件的起始下标。 */
  public synchronized int visibleFromIndex() {
    return visibleFromIndex;
  }

  public synchronized String compactionSummary() {
    return compactionSummary;
  }

  /**
   * 用摘要替换 [0, index] 区间内的可见消息。
   *
   * 只允许落在步骤结束边界上，且必须真的丢弃至少一条消息，否则返回 false。
   */
  public synchronized boolean summarizeThrough(int index, String summary) {
    Objects.requireNonNull(summary, "summary");

    if (index < 0 || index >= events.size()) {
      return false;
    }
    if (!(events.get(index).data() instanceof SessionEventData.StepEnd)) {
      return false;
    }
    if (index < visibleFromIndex) {
      return false;
    }
    if (!hasDroppableMessage(index)) {
      return false;
    }

    visibleFromIndex = index + 1;
    compactionSummary = summary;
    prunedToolResults.keySet().removeIf(seq -> seq <= index);
    return true;
  }

  /**
   * 用一段更短的文本替换某条工具结果。
   *
   * 保留消息身份、来源、工具调用关联和错误标记，只缩短文本内容。
   */
  public synchronized boolean pruneToolResult(int index, String replacement) {
    Objects.requireNonNull(replacement, "replacement");

    if (index < visibleFromIndex || index >= events.size()) {
      return false;
    }
    if (!(events.get(index).data() instanceof SessionEventData.ToolResult toolResult)) {
      return false;
    }
    if (textLength(toolResult.message()) <= replacement.length()) {
      return false;
    }

    return prunedToolResults.put(index, replacement) == null;
  }

  /** 已被裁剪的工具结果下标快照。 */
  public synchronized List<Integer> prunedToolResultIndexes() {
    return List.copyOf(prunedToolResults.keySet());
  }

  /**
   * 从同一份事件快照中派生模型消息。
   *
   * 顺序固定为：系统提示词（若存在）→ 压缩摘要 → 可见消息。
   */
  public List<Message> deriveMessages() {
    List<SessionEvent> snapshot;
    int from;
    String summary;
    Map<Integer, String> pruned;

    synchronized (this) {
      snapshot = List.copyOf(events);
      from = visibleFromIndex;
      summary = compactionSummary;
      pruned = new HashMap<>(prunedToolResults);
    }

    List<Message> messages = new ArrayList<>();

    int start = from;
    if (!snapshot.isEmpty()
        && snapshot.get(0).data() instanceof SessionEventData.SystemMessage system) {
      // 系统提示词不参与摘要替换，始终保留在第一位。
      messages.add(system.message());
      start = Math.max(from, 1);
    }

    if (summary != null) {
      messages.add(new Message.System(
          "compaction-summary",
          List.of(new TextBlock(summary)),
          new MessageSource.SystemPrompt()
      ));
    }

    for (int index = start; index < snapshot.size(); index++) {
      Message message = deriveMessage(snapshot.get(index).data());
      if (message == null) {
        continue;
      }

      String replacement = pruned.get(index);
      if (replacement != null && message instanceof Message.ToolResult toolResult) {
        message = new Message.ToolResult(
            toolResult.id(),
            List.of(new TextBlock(replacement)),
            toolResult.source(),
            toolResult.toolCallId(),
            toolResult.isError()
        );
      }

      messages.add(message);
    }

    return List.copyOf(messages);
  }

  /**
   * 将一条事件的数据转换为模型消息；不产生消息的事件返回 null。
   */
  public static Message deriveMessage(SessionEventData data) {
    if (data instanceof SessionEventData.SystemMessage event) {
      return nonEmpty(event.message());
    }
    if (data instanceof SessionEventData.DeveloperMessage event) {
      return nonEmpty(event.message());
    }
    if (data instanceof SessionEventData.UserMessage event) {
      return event.message();
    }
    if (data instanceof SessionEventData.AssistantMessage event) {
      return nonEmpty(event.message());
    }
    if (data instanceof SessionEventData.ToolResult event) {
      return event.message();
    }

    // TurnStart、TurnEnd、StepStart、StepEnd、ToolCall、压缩与失败记录只记运行事实。
    return null;
  }

  private boolean hasDroppableMessage(int index) {
    int start = Math.max(visibleFromIndex, 1);

    for (int cursor = start; cursor <= index; cursor++) {
      if (deriveMessage(events.get(cursor).data()) != null) {
        return true;
      }
    }

    return false;
  }

  private static long textLength(Message message) {
    long total = 0;
    for (ContentBlock block : message.content()) {
      if (block instanceof TextBlock text) {
        total = Math.addExact(total, text.text().length());
      }
    }
    return total;
  }

  /** 空的系统、开发者和助手消息保留在日志中，但不加入模型历史。 */
  private static Message nonEmpty(Message message) {
    return message.content().isEmpty() ? null : message;
  }
}
