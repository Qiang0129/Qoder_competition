package com.labelhub.agent.zfr.runtime.context;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.session.SessionEvent;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 请求前压缩与上下文超限恢复。
 *
 * 与参考实现的差异：这里不额外调用模型生成摘要，而是把被替换区域整理成确定性文本。
 * 标注助手单轮对话通常只有几步，这样既保留了「先裁剪工具结果、再摘要前缀」的处理顺序，
 * 又避免压缩本身再次消耗上下文、再次触发超限。
 */
public final class ContextCompactor {

  /** 始终保留最近几条工具结果原文，避免模型失去刚拿到的关键数据。 */
  private static final int KEEP_RECENT_TOOL_RESULTS = 2;

  /** 被裁剪的工具结果保留的预览长度。 */
  private static final int TOOL_PREVIEW_CHARS = 300;

  /** 摘要中保留用户问题与最终回答的长度。 */
  private static final int SUMMARY_TEXT_CHARS = 400;

  private final ContextBudget budget;
  private final TokenEstimator estimator;

  public ContextCompactor(ContextBudget budget, TokenEstimator estimator) {
    this.budget = Objects.requireNonNull(budget, "budget");
    this.estimator = Objects.requireNonNull(estimator, "estimator");
  }

  public int estimateTokens(SessionLog session, List<ToolSchema> tools) {
    return estimator.estimate(session.deriveMessages(), tools);
  }

  /**
   * 请求前压缩：超过阈值才动作，失败由调用方决定是否继续（对齐参考实现）。
   */
  public void compactIfNeeded(
      SessionLog session,
      List<ToolSchema> tools,
      CancellationToken cancellation
  ) {
    int tokens = estimateTokens(session, tools);

    if (tokens <= budget.triggerTokens()) {
      return;
    }

    reduce(session, tools, budget.targetTokens(), cancellation);
  }

  /**
   * 服务端明确报告上下文超限后调用：先裁剪工具结果，再摘要到最近一个步骤结束。
   * 只有确实减少了估算用量才允许重发一次模型请求。
   */
  public CompactionOutcome recoverOverflow(
      SessionLog session,
      List<ToolSchema> tools,
      CancellationToken cancellation
  ) {
    int before = estimateTokens(session, tools);
    int target = Math.max(1024, budget.targetTokens());
    int dropped = reduce(session, tools, target, cancellation);
    int after = estimateTokens(session, tools);

    return new CompactionOutcome(after < before, before, after, dropped);
  }

  private int reduce(
      SessionLog session,
      List<ToolSchema> tools,
      int targetTokens,
      CancellationToken cancellation
  ) {
    int dropped = 0;

    // 1. 先裁掉较早的工具结果原文，保留消息身份与调用关联。
    dropped += pruneToolResults(session, tools, targetTokens, cancellation);

    if (estimateTokens(session, tools) <= targetTokens) {
      return dropped;
    }

    // 2. 仍超出预算时，把到最近一个步骤结束为止的前缀替换成摘要。
    int boundary = session.lastStepEndIndex();
    if (boundary >= 0) {
      int droppable = countVisibleEvents(session, boundary);
      String summary = buildSummary(session, boundary);

      if (session.summarizeThrough(boundary, summary)) {
        dropped += droppable;
      }
    }

    return dropped;
  }

  private int pruneToolResults(
      SessionLog session,
      List<ToolSchema> tools,
      int targetTokens,
      CancellationToken cancellation
  ) {
    cancellation.throwIfCancelled();

    List<SessionEvent> events = session.events();
    int visibleFrom = session.visibleFromIndex();
    List<Integer> candidates = new ArrayList<>();

    for (SessionEvent event : events) {
      if (event.seq() < visibleFrom) {
        continue;
      }
      if (event.data() instanceof SessionEventData.ToolResult result
          && textLength(result.message()) > TOOL_PREVIEW_CHARS) {
        candidates.add(event.seq());
      }
    }

    // 从最旧的开始裁剪，最近的结果保持原文。
    int limit = Math.max(0, candidates.size() - KEEP_RECENT_TOOL_RESULTS);
    int pruned = 0;

    for (int index = 0; index < limit; index++) {
      cancellation.throwIfCancelled();

      int seq = candidates.get(index);
      SessionEventData data = events.get(seq).data();

      if (!(data instanceof SessionEventData.ToolResult result)) {
        continue;
      }

      String preview = describePrunedToolResult(result.message());

      if (session.pruneToolResult(seq, preview)) {
        pruned++;
      }

      if (estimateTokens(session, tools) <= targetTokens) {
        break;
      }
    }

    return pruned;
  }

  /** 用被替换区域的运行事实拼出一段确定性摘要。 */
  private String buildSummary(SessionLog session, int throughIndex) {
    List<SessionEvent> events = session.events();
    int visibleFrom = session.visibleFromIndex();

    Set<String> toolNames = new LinkedHashSet<>();
    String question = null;
    String lastAssistantText = null;
    int eventCount = 0;

    for (SessionEvent event : events) {
      if (event.seq() > throughIndex) {
        break;
      }
      if (event.seq() < visibleFrom) {
        continue;
      }

      eventCount++;
      SessionEventData data = event.data();

      if (data instanceof SessionEventData.UserMessage user) {
        String text = textOf(user.message());
        if (question == null && text != null) {
          question = text;
        }
      } else if (data instanceof SessionEventData.ToolCall call) {
        toolNames.add(call.call().name());
      } else if (data instanceof SessionEventData.AssistantMessage assistant) {
        String text = textOf(assistant.message());
        if (text != null) {
          lastAssistantText = text;
        }
      }
    }

    StringBuilder summary = new StringBuilder();
    summary.append("此前 ")
        .append(eventCount)
        .append(" 条消息（含工具调用）已压缩，任务目标不变，继续回答当前问题。\n");

    if (question != null) {
      summary.append("标注员问题：").append(truncate(question, SUMMARY_TEXT_CHARS)).append('\n');
    }
    if (!toolNames.isEmpty()) {
      summary.append("已调用工具：").append(String.join("、", toolNames)).append('\n');
    }
    if (lastAssistantText != null) {
      summary.append("此前回答要点：")
          .append(truncate(lastAssistantText, SUMMARY_TEXT_CHARS))
          .append('\n');
    }

    return summary.toString().strip();
  }

  private int countVisibleEvents(SessionLog session, int throughIndex) {
    List<SessionEvent> events = session.events();
    int visibleFrom = session.visibleFromIndex();
    int count = 0;

    for (SessionEvent event : events) {
      if (event.seq() > throughIndex) {
        break;
      }
      if (event.seq() >= visibleFrom) {
        count++;
      }
    }

    return count;
  }

  private String describePrunedToolResult(Message.ToolResult message) {
    String text = textOf(message);

    if (text == null) {
      return "[已压缩的工具结果]";
    }

    return "[已压缩的工具结果] " + truncate(text, TOOL_PREVIEW_CHARS);
  }

  private static String textOf(Message message) {
    StringBuilder builder = new StringBuilder();

    for (ContentBlock block : message.content()) {
      if (block instanceof TextBlock text) {
        if (!builder.isEmpty()) {
          builder.append('\n');
        }
        builder.append(text.text());
      }
    }

    return builder.isEmpty() ? null : builder.toString();
  }

  private static long textLength(Message message) {
    long total = 0;

    for (ContentBlock block : message.content()) {
      if (block instanceof TextBlock text) {
        total += text.text().length();
      }
    }

    return total;
  }

  private static String truncate(String value, int maxLength) {
    if (value == null) {
      return "";
    }

    return value.length() <= maxLength ? value : value.substring(0, maxLength) + "…";
  }
}
