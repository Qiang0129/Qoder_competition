package com.labelhub.agent.zfr.runtime.context;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.session.SessionEvent;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CancellationException;

/**
 * 请求前压缩与上下文超限恢复。
 *
 * 处理顺序与参考实现一致：先裁剪较早的工具结果，再把到最近一个步骤结束为止的
 * 前缀替换成检查点摘要。摘要默认由一次独立的模型调用生成，明确要求保留关键规则、
 * 标注员纠正与未解决问题；摘要失败、超时或输出为空时回退到确定性摘要，
 * 压缩本身不会让本轮请求失败。
 *
 * 原始事件始终保留在会话日志里：压缩只修改模型可见的起点，不改写或删除历史，
 * 因此压缩后的结论仍可回查原始对话。
 */
public final class ContextCompactor {

  private static final System.Logger LOG =
      System.getLogger(ContextCompactor.class.getName());

  /** 始终保留最近几条工具结果原文，避免模型失去刚拿到的关键数据。 */
  private static final int KEEP_RECENT_TOOL_RESULTS = 2;

  /** 被裁剪的工具结果保留的预览长度。 */
  private static final int TOOL_PREVIEW_CHARS = 300;

  /** 摘要中保留用户问题与最终回答的长度。 */
  private static final int SUMMARY_TEXT_CHARS = 400;

  /** 摘要中最多列举的已加载规范数与字段建议数。 */
  private static final int SUMMARY_FACT_LIMIT = 8;

  /** 送给摘要模型的记录上限，超长时保留尾部（最近的对话决定下一步）。 */
  private static final int MAX_TRANSCRIPT_CHARS = 12000;

  /** 单条消息在记录中的预览上限，避免一条长工具结果捿满配额。 */
  private static final int TRANSCRIPT_EVENT_CHARS = 1200;

  /** 检查点最终长度上限，避免摘要本身再次挤爆上下文。 */
  private static final int MAX_SUMMARY_CHARS = 4000;

  private final ContextBudget budget;
  private final TokenEstimator estimator;

  /** 未配置时为 null：只用确定性摘要，不额外调用模型。 */
  private final ContextSummarizer summarizer;

  public ContextCompactor(ContextBudget budget, TokenEstimator estimator) {
    this(budget, estimator, null);
  }

  public ContextCompactor(
      ContextBudget budget,
      TokenEstimator estimator,
      ContextSummarizer summarizer
  ) {
    this.budget = Objects.requireNonNull(budget, "budget");
    this.estimator = Objects.requireNonNull(estimator, "estimator");
    this.summarizer = summarizer;
  }

  public int estimateTokens(SessionLog session, List<ToolSchema> tools) {
    return estimator.estimate(session.deriveMessages(), tools);
  }

  /**
   * 请求前压缩：超过阈值才动作，失败由调用方决定是否继续（对齐参考实现）。
   *
   * @return 实际执行了压缩时返回前后估算与丢弃事件数，未触发时返回 null
   */
  public CompactionOutcome compactIfNeeded(
      SessionLog session,
      List<ToolSchema> tools,
      CancellationToken cancellation
  ) {
    int before = estimateTokens(session, tools);

    if (before <= budget.triggerTokens()) {
      return null;
    }

    int dropped = reduce(session, tools, budget.targetTokens(), cancellation);
    int after = estimateTokens(session, tools);

    return new CompactionOutcome(after < before, before, after, dropped);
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

    // 2. 仍超出预算时，把到最近一个步骤结束为止的前缀替换成检查点。
    dropped += summarizeThroughLastStep(session, cancellation);

    return dropped;
  }

  /**
   * 把前缀替换成检查点。
   *
   * 摘要质量不决定压缩成败：模型摘要失败时退回确定性摘要；
   * 取消信号必须继续向上抛，不能被当成「摘要失败」吞掉。
   */
  private int summarizeThroughLastStep(SessionLog session, CancellationToken cancellation) {
    int boundary = session.lastStepEndIndex();

    if (boundary < 0) {
      return 0;
    }

    int droppable = countVisibleEvents(session, boundary);
    String checkpoint = buildCheckpoint(session, boundary, cancellation);

    return session.summarizeThrough(boundary, checkpoint) ? droppable : 0;
  }

  /** 组装检查点：优先用模型摘要，附加系统校验的运行事实。 */
  private String buildCheckpoint(
      SessionLog session,
      int throughIndex,
      CancellationToken cancellation
  ) {
    Facts facts = collectFactsThrough(session, throughIndex);
    ContextSummarizer.SummaryOutput modelSummary =
        summarizeWithModel(session, throughIndex, cancellation);
    StringBuilder checkpoint = new StringBuilder();
    checkpoint.append("【会话检查点】此前 ")
        .append(facts.eventCount())
        .append(" 条消息（含工具调用）已压缩，原始事件仍保留在会话日志中，任务目标不变。\n");

    if (modelSummary != null) {
      checkpoint.append(modelSummary.text()).append('\n');
      // 模型摘要可能遗漏或误记；以下事实由会话日志直接推导，是权威版本。
      checkpoint.append("\n### 系统校验的运行事实（以此为准）\n");
    }

    checkpoint.append(renderFacts(facts));
    return truncate(checkpoint.toString().strip(), MAX_SUMMARY_CHARS);
  }

  /**
   * 返回模型摘要；未配置摘要器或调用失败时返回 null，由调用方回退。
   *
   * 成功时先把本次摘要调用的用量写进会话日志：摘要是额外的一次真实模型调用，
   * 不记录的话会话总量会偏低。
   */
  private ContextSummarizer.SummaryOutput summarizeWithModel(
      SessionLog session,
      int throughIndex,
      CancellationToken cancellation
  ) {
    if (summarizer == null) {
      return null;
    }

    String transcript = buildTranscript(session, throughIndex);

    if (transcript.isBlank()) {
      return null;
    }

    try {
      ContextSummarizer.SummaryOutput output =
          summarizer.summarize(new SummarizationInput(transcript), cancellation);

      if (output == null || output.text() == null || output.text().isBlank()) {
        return null;
      }

      recordSummaryUsage(session, output);

      return new ContextSummarizer.SummaryOutput(
          output.text().strip(), output.model(), output.usage());
    } catch (CancellationException cancelled) {
      throw cancelled;
    } catch (RuntimeException failure) {
      // 网关不支持、超时、输出为空都是可预期情况：回退而不中断本轮。
      LOG.log(
          System.Logger.Level.WARNING,
          "context summary failed, falling back to deterministic compaction: "
              + failure.getMessage()
      );
      return null;
    }
  }

  /**
   * 记录摘要调用的用量。
   *
   * 位置取最近的 StepStart：压缩总是发生在某个步骤的请求之前，这次开销算在
   * 正在进行的步骤头上，前端「本轮消耗」才不会漏掉它。
   * 找不到步骤位置时宁可不记，也不编造位置。
   * 事件追加在边界之后，不影响 summarizeThrough 的可见起点语义。
   */
  private void recordSummaryUsage(
      SessionLog session,
      ContextSummarizer.SummaryOutput output
  ) {
    if (output.usage() == null) {
      return;
    }

    long[] position = currentPosition(session);

    if (position == null) {
      return;
    }

    String model = output.model() == null || output.model().isBlank()
        ? "unknown"
        : output.model();

    try {
      session.append(new SessionEventData.ModelUsage(
          position[0], position[1], "compaction", model, output.usage()));
    } catch (RuntimeException failure) {
      // 用量只是审计事实：写不进去不影响压缩结果。
      LOG.log(System.Logger.Level.WARNING,
          "context summary usage not recorded: " + failure.getMessage());
    }
  }

  /** 最近开始的步骤位置（turn, step）；还没有开始任何步骤时返回 null。 */
  private static long[] currentPosition(SessionLog session) {
    List<SessionEvent> events = session.events();

    for (int index = events.size() - 1; index >= 0; index--) {
      if (events.get(index).data() instanceof SessionEventData.StepStart start) {
        return new long[] {start.turn(), start.step()};
      }
    }

    return null;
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

  /** 从被替换区域收集需要跨压缩保留的运行事实。 */
  private Facts collectFactsThrough(SessionLog session, int throughIndex) {
    List<SessionEvent> events = session.events();
    int visibleFrom = session.visibleFromIndex();

    Set<String> toolNames = new LinkedHashSet<>();
    Set<String> loadedSkills = new LinkedHashSet<>();
    Set<String> patchFields = new LinkedHashSet<>();
    Set<String> draftSkills = new LinkedHashSet<>();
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
        // 规范与字段建议是压缩后仍必须保留的事实：否则模型会重复加载规范，
        // 或声称已改草稿（实际只是提交了待确认建议）。
        collectFacts(call.call(), loadedSkills, patchFields, draftSkills);
      } else if (data instanceof SessionEventData.AssistantMessage assistant) {
        String text = textOf(assistant.message());
        if (text != null) {
          lastAssistantText = text;
        }
      }
    }

    return new Facts(eventCount, question, toolNames, loadedSkills, patchFields,
        draftSkills, lastAssistantText);
  }

  /** 把运行事实渲染成确定性文本，作为摘要的底线版本。 */
  private String renderFacts(Facts facts) {
    StringBuilder summary = new StringBuilder();

    if (facts.question() != null) {
      summary.append("标注员问题：")
          .append(truncate(facts.question(), SUMMARY_TEXT_CHARS))
          .append('\n');
    }
    if (!facts.toolNames().isEmpty()) {
      summary.append("已调用工具：")
          .append(String.join("、", facts.toolNames()))
          .append('\n');
    }
    if (!facts.loadedSkills().isEmpty()) {
      summary.append("此前已加载规范：")
          .append(String.join("、", limit(facts.loadedSkills())))
          .append('\n');
    }
    if (!facts.patchFields().isEmpty()) {
      summary.append("此前已提交待确认字段建议：")
          .append(String.join("、", limit(facts.patchFields())))
          .append("（是否写入草稿由标注员决定，不要假设已写入）\n");
    }
    if (!facts.draftSkills().isEmpty()) {
      summary.append("此前已提交待确认规范草稿：")
          .append(String.join("、", limit(facts.draftSkills())))
          .append("（是否保存由标注员确认，不要声称已保存）\n");
    }
    if (facts.lastAssistantText() != null) {
      summary.append("此前回答要点：")
          .append(truncate(facts.lastAssistantText(), SUMMARY_TEXT_CHARS))
          .append('\n');
    }

    return summary.toString().strip();
  }

  /**
   * 把待压缩区域拍平成纯文本记录，送给摘要模型。
   *
   * 不直接回放模型消息：区域里可能含工具调用与工具结果，从头部裁剪会破坏
   * 两者配对而遭协议拒绝；摘要只需要文本事实，拍平后不存在配对问题。
   */
  private String buildTranscript(SessionLog session, int throughIndex) {
    StringBuilder transcript = new StringBuilder();
    int visibleFrom = session.visibleFromIndex();

    for (SessionEvent event : session.events()) {
      if (event.seq() > throughIndex) {
        break;
      }
      if (event.seq() < visibleFrom) {
        continue;
      }

      String line = describeEvent(event.data());

      if (line == null || line.isBlank()) {
        continue;
      }
      if (!transcript.isEmpty()) {
        transcript.append('\n');
      }
      transcript.append(line);
    }

    String text = transcript.toString().strip();

    if (text.length() <= MAX_TRANSCRIPT_CHARS) {
      return text;
    }

    // 保留尾部：越接近当前问题，越决定下一步该做什么。
    return "（更早的记录已省略）\n"
        + text.substring(text.length() - MAX_TRANSCRIPT_CHARS);
  }

  /** 单条事件在拍平记录中的一行；运行事件不参与摘要。 */
  private String describeEvent(SessionEventData data) {
    if (data instanceof SessionEventData.SubagentNotice notice) {
      return "【只读子任务通知，参考资料】" + notice.profile() + " / " + notice.status()
          + " " + truncate(notice.result(), TRANSCRIPT_EVENT_CHARS);
    }
    if (data instanceof SessionEventData.SystemMessage system) {
      return "【系统规则】" + truncate(textOf(system.message()), TRANSCRIPT_EVENT_CHARS);
    }
    if (data instanceof SessionEventData.DeveloperMessage developer) {
      return "【规范/开发者说明】"
          + truncate(textOf(developer.message()), TRANSCRIPT_EVENT_CHARS);
    }
    if (data instanceof SessionEventData.UserMessage user) {
      return "【标注员】" + truncate(textOf(user.message()), TRANSCRIPT_EVENT_CHARS);
    }
    if (data instanceof SessionEventData.AssistantMessage assistant) {
      return "【助手】" + truncate(textOf(assistant.message()), TRANSCRIPT_EVENT_CHARS);
    }
    if (data instanceof SessionEventData.ToolCall call) {
      return "【调用工具 " + call.call().name() + "】"
          + truncate(call.call().arguments(), TOOL_PREVIEW_CHARS);
    }
    if (data instanceof SessionEventData.ToolResult result) {
      return "【工具结果 " + result.message().source().name() + "】"
          + truncate(textOf(result.message()), TOOL_PREVIEW_CHARS);
    }

    return null;
  }

  /**
   * 被替换区域里需要跨压缩保留的运行事实。
   *
   * 这些字段全部来自会话日志，不依赖模型输出，因此可以单独渲染成权威摘要。
   */
  private record Facts(
      int eventCount,
      String question,
      Set<String> toolNames,
      Set<String> loadedSkills,
      Set<String> patchFields,
      Set<String> draftSkills,
      String lastAssistantText
  ) {}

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

  /** 从工具参数里提取需要跨压缩保留的事实。 */
  private static void collectFacts(
      ToolCallBlock call,
      Set<String> loadedSkills,
      Set<String> patchFields,
      Set<String> draftSkills
  ) {
    switch (call.name()) {
      case "load_skill" -> loadedSkills.addAll(stringValues(call.arguments(), "name"));
      case "propose_patches" -> patchFields.addAll(stringValues(call.arguments(), "fieldPath"));
      case "propose_skill" -> draftSkills.addAll(stringValues(call.arguments(), "name"));
      default -> {
        // 其余工具结果压缩后不再保留细节，只留工具名。
      }
    }
  }

  /**
   * 从 JSON 参数字符串里取出某个键的字符串值。
   *
   * 这里刻意不引入 ObjectMapper：摘要必须是确定性、零模型调用的，
   * 参数不合法时只是少收集一条事实，不影响压缩本身。
   */
  private static List<String> stringValues(String json, String key) {
    if (json == null || json.isBlank()) {
      return List.of();
    }

    List<String> values = new ArrayList<>();
    String needle = "\"" + key + "\"";
    int cursor = 0;

    while (true) {
      int keyIndex = json.indexOf(needle, cursor);

      if (keyIndex < 0) {
        break;
      }

      int colon = json.indexOf(':', keyIndex + needle.length());

      if (colon < 0) {
        break;
      }

      int quote = json.indexOf('"', colon + 1);

      if (quote < 0) {
        break;
      }

      int end = json.indexOf('"', quote + 1);

      if (end < 0) {
        break;
      }

      String value = json.substring(quote + 1, end).trim();

      if (!value.isEmpty()) {
        values.add(value);
      }

      cursor = end + 1;
    }

    return values;
  }

  private static List<String> limit(Set<String> values) {
    List<String> limited = new ArrayList<>(SUMMARY_FACT_LIMIT);

    for (String value : values) {
      if (limited.size() == SUMMARY_FACT_LIMIT) {
        break;
      }
      limited.add(value);
    }

    return limited;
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
