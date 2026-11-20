package com.labelhub.agent.zfr.assistant.context;

import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.model.AssistantChatRequest;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.springframework.stereotype.Component;

/** 一次性浏览器刷新桥：后端验证过的快照到达后才允许下次模型请求。 */
@Component
public class AssistantContextRefresh {
  public record Request(String requestId, String sessionKey, String assignmentId, String itemId, String taskId) {}
  public record Answer(String requestId, AssistantChatRequest snapshot) {}
  private record Pending(Request request, String owner, long deadlineNanos,
      CompletableFuture<AssistantChatRequest> result) {}

  private final long timeoutMs;
  private final ConcurrentMap<String, Pending> pending = new ConcurrentHashMap<>();

  public AssistantContextRefresh() { this(8000); }

  AssistantContextRefresh(long timeoutMs) {
    if (timeoutMs <= 0) throw new IllegalArgumentException("timeout must be positive");
    this.timeoutMs = timeoutMs;
  }

  public AssistantChatRequest refresh(String session, String owner, AssignmentSnapshot current,
      Consumer<Request> emit, CancellationToken token) {
    token.throwIfCancelled();
    var request = new Request(UUID.randomUUID().toString(), session, current.assignmentId(), current.itemId(), current.taskId());
    var slot = new Pending(request, owner, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs), new CompletableFuture<>());
    pending.put(request.requestId(), slot);
    try (var link = token.onCancel(() -> slot.result().completeExceptionally(
        new CancellationException("context refresh cancelled")))) {
      emit.accept(request);
      try {
        return slot.result().get(Math.max(1, slot.deadlineNanos() - System.nanoTime()), TimeUnit.NANOSECONDS);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new CancellationException("context refresh interrupted");
      } catch (TimeoutException expired) {
        throw new IllegalStateException("CONTEXT_REFRESH_EXPIRED: 无法确认当前草稿，请重新提问", expired);
      } catch (ExecutionException failed) {
        if (failed.getCause() instanceof CancellationException cancelled) throw cancelled;
        throw new IllegalStateException("CONTEXT_REFRESH_FAILED", failed.getCause());
      }
    } finally {
      pending.remove(request.requestId(), slot);
    }
  }

  /** 仅内部可信后端可提交快照；用户输入无法替换上下文的身份或归属。 */
  public boolean answer(Answer answer) {
    if (answer == null || answer.snapshot() == null || answer.requestId() == null) return false;
    Pending slot = pending.get(answer.requestId());
    var snapshot = answer.snapshot();
    if (slot == null || System.nanoTime() >= slot.deadlineNanos()
        || !Objects.equals(slot.owner(), snapshot.labelerId())
        || !Objects.equals(slot.request().sessionKey(), snapshot.sessionKey())
        || !Objects.equals(slot.request().assignmentId(), snapshot.assignmentId())
        || !Objects.equals(slot.request().itemId(), snapshot.itemId())
        || !Objects.equals(slot.request().taskId(), snapshot.taskId())) return false;
    return slot.result().complete(snapshot);
  }
}
