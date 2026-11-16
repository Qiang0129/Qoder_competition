package com.labelhub.agent.zfr.assistant.interaction;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.stereotype.Component;

/**
 * 待回答提问的注册表。
 *
 * ReAct 循环以同步方式执行工具，主动提问必须把「等待答案」变成一次
 * 有上限的阻塞：请求 ID 登记到这里，前端回答后由 HTTP 端点补全结果，
 * 工具线程随即结束等待继续跑下一步。
 *
 * 只在单实例内有效：agent_zfr 目前是无状态单实例部署，未做跨节点广播。
 */
@Component
public class AssistantInteractionRegistry {

  private final Map<String, Pending> pending = new ConcurrentHashMap<>();

  /** 登记一次等待；同一请求 ID 不允许重复登记。 */
  public Pending register(String sessionKey, String requestId) {
    Pending created = new Pending(sessionKey);
    Pending existing = pending.putIfAbsent(requestId, created);

    if (existing != null) {
      throw new IllegalStateException("duplicate assistant interaction id: " + requestId);
    }

    return created;
  }

  /** 取消登记；工具结束时无论成功超时都必须调用，避免内存泄漏。 */
  public void remove(String requestId) {
    pending.remove(requestId);
  }

  /**
   * 提交答案。
   *
   * 请求 ID 不存在或会话不匹配时返回 false，调用方据此返回 404/409，
   * 而不是静默成功让前端以为答案已经生效。
   */
  public boolean answer(String sessionKey, String requestId, String answerText) {
    Pending current = pending.get(requestId);

    if (current == null) {
      return false;
    }

    // 会话键由 backend 校验后给出；两边都有值时必须一致，防止跨会话串答。
    if (current.sessionKey() != null && sessionKey != null
        && !current.sessionKey().equals(sessionKey)) {
      return false;
    }

    return current.complete(answerText);
  }

  /** 当前等待中的提问数量，用于健康检查与排查。 */
  public int size() {
    return pending.size();
  }

  /** 一次等待中的提问。 */
  public static final class Pending {

    private final String sessionKey;
    private final CompletableFuture<String> future = new CompletableFuture<>();

    private Pending(String sessionKey) {
      this.sessionKey = sessionKey;
    }

    public String sessionKey() {
      return sessionKey;
    }

    private boolean complete(String answerText) {
      return future.complete(answerText == null ? "" : answerText);
    }

    /**
     * 阻塞等待答案。
     *
     * 以 250ms 为片轮询而不是一次长 wait：客户端断开时必须尽快退出，
     * 否则工具线程会一直挂到超时。
     *
     * @return 答案文本；超时或取消返回 null
     */
    public String await(long timeoutMs, CancellationToken cancellation) {
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(1000, timeoutMs));

      while (true) {
        if (cancellation != null && cancellation.isCancelled()) {
          future.cancel(true);
          return null;
        }

        long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());

        if (remainingMs <= 0) {
          future.cancel(true);
          return null;
        }

        try {
          return future.get(Math.min(remainingMs, 250), TimeUnit.MILLISECONDS);
        } catch (TimeoutException stillWaiting) {
          // 继续下一片等待。
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
          return null;
        } catch (ExecutionException failed) {
          if (failed.getCause() instanceof CancellationException) {
            return null;
          }
          throw new IllegalStateException("assistant interaction failed", failed.getCause());
        } catch (CancellationException cancelled) {
          return null;
        }
      }
    }
  }
}