package com.labelhub.agent.zfr.runtime.session;

import com.labelhub.agent.zfr.runtime.llm.TokenUsageTotals;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 从会话日志统计出的 token 用量。
 *
 * 统计口径与参考实现一致：用量是已发生事实，压缩与工具结果裁剪都不会让历史消耗变小，
 * 因此这里只读事件、不读可见起点。主链路按用途分桶：
 *
 * <ul>
 *   <li>{@code chat}：对话步骤里的模型调用，重试各算一次；</li>
 *   <li>{@code compaction}：上下文压缩的摘要调用，是额外的一次真实计费；</li>
 *   <li>{@code subagents}：子 Agent 会话汇总，由父会话的 subagent/usage 事件带入。</li>
 * </ul>
 *
 * {@code untrackedCalls} 记录没带回用量的步骤数：网关未开 include_usage 时它等于步骤数，
 * 此时总量只反映「能统计到的部分」，页面应据此提示而不是假装精确。
 */
public record SessionTokenUsage(
    TokenUsageTotals chat,
    TokenUsageTotals compaction,
    TokenUsageTotals subagents,
    int untrackedCalls
) {

  public static final SessionTokenUsage EMPTY = new SessionTokenUsage(
      TokenUsageTotals.EMPTY,
      TokenUsageTotals.EMPTY,
      TokenUsageTotals.EMPTY,
      0
  );

  /** 摘要调用与子 Agent 的用量同样需要落库，但页面只用它的总量。 */
  private static final String PURPOSE_COMPACTION = "compaction";

  public SessionTokenUsage {
    Objects.requireNonNull(chat, "chat");
    Objects.requireNonNull(compaction, "compaction");
    Objects.requireNonNull(subagents, "subagents");

    if (untrackedCalls < 0) {
      throw new IllegalArgumentException("untrackedCalls must not be negative");
    }
  }

  /** 会话总消耗：主链路 + 摘要 + 子 Agent。 */
  public TokenUsageTotals total() {
    return chat.merge(compaction).merge(subagents);
  }

  /** 没有任何用量事件时为 true，调用方可据此跳过展示。 */
  public boolean isEmpty() {
    return total().calls() == 0;
  }

  /** 整个会话的用量。 */
  public static SessionTokenUsage read(SessionLog session) {
    return readSince(session, 0);
  }

  /**
   * 指定轮次的用量：前端展示「本轮消耗」，会话总量不受影响。
   */
  public static SessionTokenUsage readTurn(SessionLog session, long turn) {
    Objects.requireNonNull(session, "session");

    Accumulator accumulator = new Accumulator();

    for (SessionEvent event : session.events()) {
      SessionEventData data = event.data();
      Long eventTurn = turnOf(data);

      if (eventTurn != null && eventTurn == turn) {
        accumulator.add(data);
      }
    }

    return accumulator.build();
  }

  /**
   * 从指定事件下标开始统计。
   *
   * 下标用于「从本轮开始」这类局部统计；会话总量请直接用 {@link #read(SessionLog)}。
   */
  public static SessionTokenUsage readSince(SessionLog session, int fromIndex) {
    Objects.requireNonNull(session, "session");

    List<SessionEvent> events = session.events();
    Accumulator accumulator = new Accumulator();

    for (SessionEvent event : events) {
      if (event.seq() < fromIndex) {
        continue;
      }
      accumulator.add(event.data());
    }

    return accumulator.build();
  }

  private static Long turnOf(SessionEventData data) {
    if (data instanceof SessionEventData.ModelUsage usage) {
      return usage.turn();
    }
    if (data instanceof SessionEventData.SubagentUsage usage) {
      return usage.turn();
    }
    if (data instanceof SessionEventData.StepStart step) {
      return step.turn();
    }

    return null;
  }

  /** 单次遍历的累加器：避免在循环里反复创建 record。 */
  private static final class Accumulator {

    private TokenUsageTotals chat = TokenUsageTotals.EMPTY;
    private TokenUsageTotals compaction = TokenUsageTotals.EMPTY;
    private TokenUsageTotals subagents = TokenUsageTotals.EMPTY;

    /** 已带回用量的步骤，key 为 turn:step，用于识别未上报的步骤。 */
    private final Set<String> steppedWithUsage = new HashSet<>();

    /** 出现过的步骤，用于计算 {@code untrackedCalls}。 */
    private final Set<String> steps = new HashSet<>();

    private void add(SessionEventData data) {
      if (data instanceof SessionEventData.ModelUsage usage) {
        if (PURPOSE_COMPACTION.equals(usage.purpose())) {
          compaction = compaction.merge(TokenUsageTotals.of(usage.usage()));
        } else {
          // 子 Agent 内部调用记在自己的会话里，父会话只用 subagent/usage 汇总，
          // 万一有别的用途也归到主链路，避免任何一次计费被丢掉。
          chat = chat.merge(TokenUsageTotals.of(usage.usage()));
        }
        if (!PURPOSE_COMPACTION.equals(usage.purpose())) {
          steppedWithUsage.add(key(usage.turn(), usage.step()));
        }
      } else if (data instanceof SessionEventData.SubagentUsage usage) {
        subagents = subagents.merge(usage.totals());
      } else if (data instanceof SessionEventData.StepStart step) {
        steps.add(key(step.turn(), step.step()));
      }
    }

    private SessionTokenUsage build() {
      int untracked = 0;

      for (String step : steps) {
        if (!steppedWithUsage.contains(step)) {
          untracked++;
        }
      }

      return new SessionTokenUsage(chat, compaction, subagents, untracked);
    }

    private static String key(long turn, long step) {
      return turn + ":" + step;
    }
  }
}
