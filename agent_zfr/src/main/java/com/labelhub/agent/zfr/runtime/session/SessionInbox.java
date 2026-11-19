package com.labelhub.agent.zfr.runtime.session;

import com.labelhub.agent.zfr.runtime.llm.Message;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 一轮任务运行期间的补充指令信箱。
 *
 * 语义与参考实现一致：
 * 1. 收到新消息先写「已排队」事件，再进内存队列——持久化先于内存，崩溃后不丢排队事实；
 * 2. 只在步骤边界领取（上一次模型请求与工具结果都已成对落盘），已发出的请求保持原样；
 * 3. 领取时把「用户消息」与「已结算」写在同一批次：分两次写会在中途退出后产生
 *    「领取了却没结算」的空档，恢复时同一条消息会被再次领取；
 * 4. 本轮结束时仍未领取的消息结算为未执行，重启后不会自动执行。
 *
 * 所有入口共用同一把锁：等到收尾阶段再追加消息时直接拒绝，而不是收下一条
 * 没人处理的指令。
 */
public final class SessionInbox {

  /** 单轮排队上限；超过后明确拒绝，而不是无限堆积。 */
  public static final int DEFAULT_MAX_PENDING = 16;

  /**
   * 排队、领取、未执行的实时回调。
   *
   * 只用于推送前端状态：实现必须吞掉自身异常，也不能依赖调用线程的锁。
   * 回调在信箱锁之外触发，避免慢客户端阻塞领取。
   */
  public interface Listener {

    Listener NONE = new Listener() {};

    default void queued(Message.User message) {
    }

    default void claimed(Message.User message) {
    }

    default void unclaimed(String messageId) {
    }
  }

  private final SessionLog session;

  private final int maxPending;

  /** 按到达顺序保存未领取的消息。 */
  private final Map<String, Message.User> pending = new LinkedHashMap<>();

  /** 出现过的消息 ID：用于拒绝重复投递，也便于排查。 */
  private final Set<String> seen = new HashSet<>();

  /** 本轮已进入收尾；此后追加一律拒绝。 */
  private boolean closed;

  private volatile Listener listener = Listener.NONE;

  public SessionInbox(SessionLog session) {
    this(session, DEFAULT_MAX_PENDING);
  }

  public SessionInbox(SessionLog session, int maxPending) {
    this.session = Objects.requireNonNull(session, "session");
    this.maxPending = maxPending < 1 ? DEFAULT_MAX_PENDING : maxPending;
    restore();
  }

  /** 挂上实时回调；传 null 等于取消。 */
  public void listener(Listener listener) {
    this.listener = listener == null ? Listener.NONE : listener;
  }

  /** 从事件日志重建待领取队列：已领取或已结算的消息都不再恢复。 */
  private void restore() {
    for (SessionEvent event : session.events()) {
      SessionEventData data = event.data();

      if (data instanceof SessionEventData.InboxQueued queued) {
        Message.User message = queued.message();
        pending.put(message.id(), message);
        seen.add(message.id());
      } else if (data instanceof SessionEventData.InboxSettled settled) {
        pending.remove(settled.messageId());
      }
    }
  }

  /** 追加一条补充指令；不满足条件时抛出异常由入口转成 409/400。 */
  public void append(Message.User message) {
    Objects.requireNonNull(message, "message");

    synchronized (this) {
      if (closed) {
        throw new IllegalStateException("本轮已进入收尾，请作为新消息发送");
      }
      if (pending.size() >= maxPending) {
        throw new IllegalStateException("补充消息过多，请等待下一步读取");
      }
      if (!seen.add(message.id())) {
        throw new IllegalArgumentException("消息已发送，请勿重复发送");
      }

      // 先持久化排队事实：进程退出后仍然能看到「收到但没执行」。
      session.append(new SessionEventData.InboxQueued(message));
      pending.put(message.id(), message);
    }

    notifyQueued(message);
  }

  public synchronized boolean hasPending() {
    return !pending.isEmpty();
  }

  public synchronized int pendingCount() {
    return pending.size();
  }

  /**
   * 领取全部待处理消息。
   *
   * 调用点必须在步骤边界：用户消息会紧跟在上一组工具结果之后进入历史，
   * 模型下一次请求就能看到，而当前已发出的请求不会被打断。
   */
  public List<Message.User> claim() {
    List<Message.User> messages;

    synchronized (this) {
      if (pending.isEmpty()) {
        return List.of();
      }

      messages = List.copyOf(pending.values());
      List<SessionEventData> batch = new ArrayList<>(messages.size() * 2);

      for (Message.User message : messages) {
        batch.add(new SessionEventData.UserMessage(message));
        batch.add(new SessionEventData.InboxSettled(message.id(), true));
      }

      session.appendBatch(batch);
      pending.clear();
    }

    for (Message.User message : messages) {
      notifyClaimed(message);
    }

    return messages;
  }

  /** 结束本轮：拒绝后续追加，并把剩余消息结算为未执行。 */
  public void close() {
    synchronized (this) {
      closed = true;
    }

    settleUnclaimed();
  }

  /** 只结算不关闭，供恢复流程补记上一次进程遗留的排队消息。 */
  public void settleUnclaimed() {
    List<String> unclaimed;

    synchronized (this) {
      if (pending.isEmpty()) {
        return;
      }

      unclaimed = List.copyOf(pending.keySet());
      List<SessionEventData> batch = new ArrayList<>(unclaimed.size());

      for (String messageId : unclaimed) {
        batch.add(new SessionEventData.InboxSettled(messageId, false));
      }

      session.appendBatch(batch);
      pending.clear();
    }

    for (String messageId : unclaimed) {
      notifyUnclaimed(messageId);
    }
  }

  /** 推送失败只影响前端状态，不影响已持久化的事实。 */
  private void notifyQueued(Message.User message) {
    try {
      listener.queued(message);
    } catch (RuntimeException ignored) {
      // 实时视图本来就不是事实来源，忽略即可。
    }
  }

  private void notifyClaimed(Message.User message) {
    try {
      listener.claimed(message);
    } catch (RuntimeException ignored) {
      // 同上。
    }
  }

  private void notifyUnclaimed(String messageId) {
    try {
      listener.unclaimed(messageId);
    } catch (RuntimeException ignored) {
      // 同上。
    }
  }
}
