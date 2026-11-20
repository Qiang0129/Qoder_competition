package com.labelhub.agent.zfr.runtime.tool.intercept;

import com.labelhub.agent.zfr.runtime.CancellationSource;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** 超时仅通知合作式取消，实际调用结算前绝不提前完成，也不自动重试。 */
public final class ToolTimeoutPolicy {
  private ToolTimeoutPolicy() {}
  private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(1, r -> {
    Thread t = new Thread(r, "tool-deadline"); t.setDaemon(true); return t;
  });
  static { TIMER.setRemoveOnCancelPolicy(true); }

  public static CompletionStage<ToolExecutionResult> execute(long budgetMs, CancellationToken parent,
      Function<CancellationToken, CompletionStage<ToolExecutionResult>> body) {
    CancellationSource source = new CancellationSource();
    // 0=运行，1=调用者取消，2=超时，3=已结算；以首次取消原因分类。
    AtomicInteger state = new AtomicInteger();
    CancellationToken.Registration link = parent.onCancel(() -> {
      if (state.compareAndSet(0, 1)) source.cancel();
    });
    ScheduledFuture<?> timer = budgetMs > 0 ? TIMER.schedule(() -> {
      if (state.compareAndSet(0, 2)) source.cancel();
    }, budgetMs, TimeUnit.MILLISECONDS) : null;
    CompletionStage<ToolExecutionResult> stage;
    try { stage = Objects.requireNonNull(body.apply(source.token())); }
    catch (RuntimeException failure) { stage = CompletableFuture.failedFuture(failure); }
    catch (Error fatal) { if (timer != null) timer.cancel(false); link.close(); throw fatal; }
    return stage.handle((result, failure) -> {
      int reason = state.getAndSet(3);
      if (timer != null) timer.cancel(false);
      link.close();
      if (failure != null) throw new CompletionException(failure);
      Objects.requireNonNull(result);
      if ("TOOL_OUTCOME_UNKNOWN".equals(result.errorCode())
          || "TOOL_POST_INTERCEPTOR_FAILED".equals(result.errorCode())) return result;
      if (reason == 2) return classified("TOOL_TIMEOUT", "工具超时，已请求取消并等待结算；已发生操作不会回滚，请勿自动重试。", result);
      if (reason == 1 && !result.isError()) return classified("TOOL_ABORTED", "调用已取消，工具已结算；已发生操作不会回滚。", result);
      return result;
    });
  }

  private static ToolExecutionResult classified(String code, String text, ToolExecutionResult settled) {
    var content = new java.util.ArrayList<com.labelhub.agent.zfr.runtime.llm.ContentBlock>();
    content.add(new com.labelhub.agent.zfr.runtime.llm.TextBlock(code + ": " + text));
    content.addAll(settled.content());
    return new ToolExecutionResult(content, true, code, settled.additionalContexts(), false);
  }
}
