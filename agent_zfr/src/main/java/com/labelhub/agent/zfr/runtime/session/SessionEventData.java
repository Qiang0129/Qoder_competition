package com.labelhub.agent.zfr.runtime.session;

import com.labelhub.agent.zfr.runtime.llm.LlmFailure;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.TokenUsage;
import com.labelhub.agent.zfr.runtime.llm.TokenUsageTotals;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import java.util.Objects;

/**
 * 会话事件的数据。
 *
 * 运行事件只记录事实，不产生模型可见消息；消息事件参与 deriveMessages。
 */
public sealed interface SessionEventData
    permits SessionEventData.TurnStart,
            SessionEventData.TurnEnd,
            SessionEventData.StepStart,
            SessionEventData.StepEnd,
            SessionEventData.ModelRequestError,
            SessionEventData.ModelUsage,
            SessionEventData.SubagentUsage,
            SessionEventData.SubagentTask,
            SessionEventData.SubagentNotice,
            SessionEventData.ContextCompaction,
            SessionEventData.SystemMessage,
            SessionEventData.DeveloperMessage,
            SessionEventData.UserMessage,
            SessionEventData.AssistantMessage,
            SessionEventData.ToolCall,
            SessionEventData.ToolResult,
            SessionEventData.InboxQueued,
            SessionEventData.InboxSettled {

  String type();

  /** 完成通知在主 Loop 安全边界写入；每个 activation 只交付一次。 */
  record SubagentNotice(long turn, long step, String taskId, int activation, String profile,
      String status, String result) implements SessionEventData {
    public String type() { return "subagent/notice"; }
  }

  /** 父会话内的子任务清单，恢复只还原句柄，不自动启动任务。 */
  record SubagentTask(String taskId, String childSessionId, String profileId, String status,
      int activation, String assignmentId, String itemId, boolean reported, int seedThroughSeq, int usageFrom) implements SessionEventData {
    public String type() { return "subagent/task"; }
  }


  /** 一轮任务开始。 */
  record TurnStart(long turn) implements SessionEventData {

    public TurnStart {
      requireNonNegative(turn, "turn");
    }

    @Override
    public String type() {
      return "turn/start";
    }
  }

  /** 一轮任务结束。 */
  record TurnEnd(long turn, TurnEndReason reason) implements SessionEventData {

    public TurnEnd {
      requireNonNegative(turn, "turn");
      Objects.requireNonNull(reason, "reason");
    }

    @Override
    public String type() {
      return "turn/end";
    }
  }

  /** 一个步骤开始：一次模型请求加它提出的工具调用。 */
  record StepStart(long turn, long step) implements SessionEventData {

    public StepStart {
      requirePosition(turn, step);
    }

    @Override
    public String type() {
      return "step/start";
    }
  }

  /** 一个步骤结束，可作为上下文压缩的安全边界。 */
  record StepEnd(long turn, long step) implements SessionEventData {

    public StepEnd {
      requirePosition(turn, step);
    }

    @Override
    public String type() {
      return "step/end";
    }
  }

  /** 请求失败记录不进入模型可见消息；attempt 从 1 开始，最多为 2。 */
  record ModelRequestError(
      long turn, long step, int attempt, LlmFailure failure
  ) implements SessionEventData {

    public ModelRequestError {
      requirePosition(turn, step);
      if (attempt < 1 || attempt > 2) {
        throw new IllegalArgumentException("Invalid model request attempt");
      }
      Objects.requireNonNull(failure, "failure");
    }

    @Override
    public String type() {
      return "model/request-error";
    }
  }

  /**
   * 一次模型调用的 token 用量。
   *
   * 只记录事实，不进入模型可见消息；重试的每次请求都单独记录，
   * 因此会话总量与真实计费一致。
   *
   * @param purpose 调用用途：chat（主链路）/ compaction（摘要）/ subagent（子 Agent）
   */
  record ModelUsage(
      long turn,
      long step,
      String purpose,
      String model,
      TokenUsage usage
  ) implements SessionEventData {

    public ModelUsage {
      requirePosition(turn, step);
      requireText(purpose, "purpose");
      requireText(model, "model");
      Objects.requireNonNull(usage, "usage");
    }

    @Override
    public String type() {
      return "model/usage";
    }
  }

  /**
   * 子 Agent 一次激活的汇总用量。
   *
   * 子会话有自己完整的用量事件，但父会话统计不能只读自己的日志；
   * 这里把子会话已报告的总量合并进来，避免主链路看起来「很便宜」。
   */
  record SubagentUsage(
      long turn,
      long step,
      String profileId,
      String childSessionId,
      String status,
      TokenUsageTotals totals
  ) implements SessionEventData {

    public SubagentUsage {
      requirePosition(turn, step);
      requireText(profileId, "profileId");
      requireText(childSessionId, "childSessionId");
      requireText(status, "status");
      Objects.requireNonNull(totals, "totals");
    }

    @Override
    public String type() {
      return "subagent/usage";
    }
  }

  /** 一次上下文压缩的证据，不进入模型可见消息。 */
  record ContextCompaction(
      long turn,
      long step,
      int beforeTokens,
      int afterTokens,
      int droppedEvents,
      boolean canRetry
  ) implements SessionEventData {

    public ContextCompaction {
      requirePosition(turn, step);
      requireNonNegative(beforeTokens, "beforeTokens");
      requireNonNegative(afterTokens, "afterTokens");
      requireNonNegative(droppedEvents, "droppedEvents");
    }

    @Override
    public String type() {
      return "context/compaction";
    }
  }

  /** 系统提示词进入模型历史。 */
  record SystemMessage(Message.System message) implements SessionEventData {

    public SystemMessage {
      Objects.requireNonNull(message, "message");
    }

    @Override
    public String type() {
      return "system/message";
    }
  }

  /** 开发者消息进入模型历史。 */
  record DeveloperMessage(Message.Developer message) implements SessionEventData {

    public DeveloperMessage {
      Objects.requireNonNull(message, "message");
    }

    @Override
    public String type() {
      return "developer/message";
    }
  }

  /** 用户输入或上下文消息进入模型历史。 */
  record UserMessage(Message.User message) implements SessionEventData {

    public UserMessage {
      Objects.requireNonNull(message, "message");
    }

    @Override
    public String type() {
      return "user/message";
    }
  }

  /**
   * 已提交的助手消息。
   *
   * @param interrupted 是否是在取消时保留下来的部分输出
   */
  record AssistantMessage(
      long turn,
      long step,
      Message.Assistant message,
      boolean interrupted
  ) implements SessionEventData {

    public AssistantMessage {
      requirePosition(turn, step);
      Objects.requireNonNull(message, "message");
    }

    @Override
    public String type() {
      return "assistant/message";
    }
  }

  /** 记录模型提出的一次工具调用；不证明工具已经开始或完成执行。 */
  record ToolCall(long turn, long step, ToolCallBlock call) implements SessionEventData {

    public ToolCall {
      requirePosition(turn, step);
      Objects.requireNonNull(call, "call");
    }

    @Override
    public String type() {
      return "tool/call";
    }
  }

  /**
   * 运行中补充的指令已排队。
   *
   * 排队只是事实，不进入模型可见消息：真正的用户消息由领取时的
   * {@link UserMessage} 写入，这样「排队过但没执行」的消息不会污染历史。
   */
  record InboxQueued(Message.User message) implements SessionEventData {

    public InboxQueued {
      Objects.requireNonNull(message, "message");
    }

    @Override
    public String type() {
      return "inbox/queued";
    }
  }

  /**
   * 排队指令已结算。
   *
   * claimed=true 表示已在步骤边界领取并写入了用户消息；
   * claimed=false 表示本轮结束（停止、超限、失败或重启恢复）时仍未领取，
   * 这部分消息不会在重启后自动执行。
   */
  record InboxSettled(String messageId, boolean claimed) implements SessionEventData {

    public InboxSettled {
      requireText(messageId, "messageId");
    }

    @Override
    public String type() {
      return "inbox/settled";
    }
  }

  /** 工具结果进入模型历史。 */
  record ToolResult(long turn, long step, Message.ToolResult message) implements SessionEventData {

    public ToolResult {
      requirePosition(turn, step);
      Objects.requireNonNull(message, "message");
    }

    @Override
    public String type() {
      return "tool/result";
    }
  }

  private static void requirePosition(long turn, long step) {
    requireNonNegative(turn, "turn");
    requireNonNegative(step, "step");
  }

  private static void requireNonNegative(long value, String name) {
    if (value < 0) {
      throw new IllegalArgumentException(name + " must not be negative");
    }
  }

  private static void requireText(String value, String name) {
    Objects.requireNonNull(value, name);

    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
