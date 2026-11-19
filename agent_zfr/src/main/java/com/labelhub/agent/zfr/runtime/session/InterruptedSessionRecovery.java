package com.labelhub.agent.zfr.runtime.session;

import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 恢复被进程退出打断的会话。
 *
 * 只补记事实，不重跑模型、不重执行工具：
 * 1. 对已提出但没有结果的工具调用补一条 TOOL_OUTCOME_UNKNOWN 结果；
 * 2. 补记未结束步骤的 step/end；
 * 3. 补记本轮 turn/end（Interrupted）。
 *
 * 这样恢复后的日志仍然满足「助手工具调用与工具结果成对」的约束，
 * 下一次请求可以安全地在同一会话上继续，而不会把半截的工具调用发给模型。
 */
public final class InterruptedSessionRecovery {

  /** 补记结果时使用的措辞与运行期工具异常保持一致。 */
  static final String OUTCOME_UNKNOWN = "TOOL_OUTCOME_UNKNOWN: The previous process exited "
      + "before this tool result was recorded. The tool may have produced side effects. "
      + "Do not automatically retry";

  private InterruptedSessionRecovery() {
  }

  /**
   * 检查并补记未收尾的一轮。
   *
   * @return 是否确实补记了事件
   */
  public static boolean recover(SessionLog session) {
    List<SessionEvent> events = session.events();
    long openTurn = findOpenTurn(events);

    if (openTurn < 0) {
      return false;
    }

    long openStep = -1;
    Map<String, ToolCallBlock> pendingCalls = new LinkedHashMap<>();
    Set<String> settledCalls = new HashSet<>();

    for (SessionEvent event : events) {
      SessionEventData data = event.data();

      if (data instanceof SessionEventData.StepStart start && start.turn() == openTurn) {
        openStep = start.step();
        pendingCalls.clear();
        settledCalls.clear();
      } else if (data instanceof SessionEventData.StepEnd end && end.turn() == openTurn) {
        openStep = -1;
        pendingCalls.clear();
        settledCalls.clear();
      } else if (data instanceof SessionEventData.ToolCall call
          && call.turn() == openTurn
          && call.step() == openStep) {
        pendingCalls.putIfAbsent(call.call().id(), call.call());
      } else if (data instanceof SessionEventData.ToolResult result
          && result.turn() == openTurn
          && result.step() == openStep) {
        settledCalls.add(result.message().toolCallId());
      }
    }

    List<String> unknownCalls = new ArrayList<>();

    if (openStep > 0) {
      for (Map.Entry<String, ToolCallBlock> entry : pendingCalls.entrySet()) {
        if (settledCalls.contains(entry.getKey())) {
          continue;
        }

        unknownCalls.add(entry.getValue().name());
        session.append(new SessionEventData.ToolResult(
            openTurn,
            openStep,
            new Message.ToolResult(
                UUID.randomUUID().toString(),
                List.of(new TextBlock(OUTCOME_UNKNOWN)),
                new MessageSource.Tool(entry.getValue().name()),
                entry.getKey(),
                true
            )
        ));
      }

      session.append(new SessionEventData.StepEnd(openTurn, openStep));
    }

    String detail = unknownCalls.isEmpty()
        ? "Recovered after the process exited before the turn was closed"
        : "Recovered after the process exited; unconfirmed tools: " + String.join(", ", unknownCalls);

    // 上一次进程遗留的排队消息结算为「未执行」：前端能看到它们没有生效，
    // 重启后也不会自动执行。必须在写入 turn/end 之前完成。
    new SessionInbox(session).settleUnclaimed();

    session.append(new SessionEventData.TurnEnd(
        openTurn,
        new TurnEndReason.Interrupted(detail)
    ));
    session.commitState(SessionState.STATUS_INTERRUPTED, "INTERRUPTED", detail);

    return true;
  }

  /** 返回最后一个没有 turn/end 的轮次编号，没有时返回 -1。 */
  private static long findOpenTurn(List<SessionEvent> events) {
    long openTurn = -1;

    for (SessionEvent event : events) {
      if (event.data() instanceof SessionEventData.TurnStart start) {
        openTurn = start.turn();
      } else if (event.data() instanceof SessionEventData.TurnEnd) {
        openTurn = -1;
      }
    }

    return openTurn;
  }
}
