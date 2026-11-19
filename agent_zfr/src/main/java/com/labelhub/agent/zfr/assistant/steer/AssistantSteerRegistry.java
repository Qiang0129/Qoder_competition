package com.labelhub.agent.zfr.assistant.steer;

import com.labelhub.agent.zfr.runtime.ReactLoopAgent;
import com.labelhub.agent.zfr.runtime.llm.Message;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 运行中补充指令的入口登记表。
 *
 * SSE 连接持有本轮的执行对象，而补充指令走的是另一条 HTTP 请求；
 * 这里用「会话 ID → 正在运行的一轮」把两者接起来。只登记、不创建：
 * 没有正在运行的一轮时直接返回 409，由前端改成新开一轮。
 *
 * 登记与注销都以对象身份为准：同一会话的上一轮还在收尾、下一轮已经进来时，
 * 注销旧对象不会误删新对象。
 */
@Component
public final class AssistantSteerRegistry {

  /** 会话 ID → 本轮执行对象；只在 runTurn 期间存在。 */
  private final Map<String, ReactLoopAgent> running = new ConcurrentHashMap<>();

  public void register(String sessionId, ReactLoopAgent agent) {
    if (sessionId == null || sessionId.isBlank() || agent == null) {
      return;
    }

    running.put(sessionId, agent);
  }

  public void unregister(String sessionId, ReactLoopAgent agent) {
    if (sessionId == null || sessionId.isBlank() || agent == null) {
      return;
    }

    running.remove(sessionId, agent);
  }

  /**
   * 把一条补充指令放进指定会话的排队队列。
   *
   * 排队本身已经由信箱落盘，这里的返回值只描述「接没接」：
   * 前端据此决定提示「已插队，下一步生效」还是「本轮已结束，请重新提问」。
   */
  public SteerOutcome steer(String sessionId, Message.User message) {
    Objects.requireNonNull(message, "message");

    if (sessionId == null || sessionId.isBlank()) {
      return SteerOutcome.invalid("sessionKey is required");
    }

    ReactLoopAgent agent = running.get(sessionId);

    if (agent == null) {
      return SteerOutcome.notRunning("没有正在运行的一轮，请作为新消息发送");
    }

    if (!agent.acceptsSteering()) {
      return SteerOutcome.busy("本轮已进入收尾，请作为新消息发送");
    }

    try {
      agent.steer(message);
      return SteerOutcome.queued(message.id());
    } catch (IllegalStateException rejected) {
      return SteerOutcome.busy(rejected.getMessage());
    } catch (IllegalArgumentException invalid) {
      return SteerOutcome.invalid(invalid.getMessage());
    }
  }

  /** 补充指令的受理结果；HTTP 状态由控制层映射。 */
  public record SteerOutcome(Status status, String messageId, String detail) {

    public enum Status {
      /** 已排队，下一个步骤边界领取。 */
      QUEUED,
      /** 该会话当前没有运行中的一轮。 */
      NOT_RUNNING,
      /** 已进入收尾或队列已满。 */
      BUSY,
      /** 入参或消息 ID 不合法。 */
      INVALID
    }

    static SteerOutcome queued(String messageId) {
      return new SteerOutcome(Status.QUEUED, messageId, "已排队，将在下一步生效");
    }

    static SteerOutcome notRunning(String detail) {
      return new SteerOutcome(Status.NOT_RUNNING, null, detail);
    }

    static SteerOutcome busy(String detail) {
      return new SteerOutcome(
          Status.BUSY,
          null,
          detail == null || detail.isBlank() ? "当前无法接收补充指令" : detail);
    }

    static SteerOutcome invalid(String detail) {
      return new SteerOutcome(
          Status.INVALID,
          null,
          detail == null || detail.isBlank() ? "补充指令不合法" : detail);
    }
  }
}
