package com.labelhub.agent.zfr.runtime.session;

import com.labelhub.agent.zfr.runtime.llm.LlmFailure;
import com.labelhub.agent.zfr.runtime.llm.Message;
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
            SessionEventData.ContextCompaction,
            SessionEventData.SystemMessage,
            SessionEventData.DeveloperMessage,
            SessionEventData.UserMessage,
            SessionEventData.AssistantMessage,
            SessionEventData.ToolCall,
            SessionEventData.ToolResult {

  String type();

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
}
