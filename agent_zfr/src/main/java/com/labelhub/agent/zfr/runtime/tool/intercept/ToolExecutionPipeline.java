package com.labelhub.agent.zfr.runtime.tool.intercept;

import com.labelhub.agent.zfr.runtime.tool.*;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** 策略快照贯穿一次调用；所有 after 完成后由外层保留最终结果。 */
public final class ToolExecutionPipeline {
  private final List<ToolExecutionInterceptor> policies;
  public ToolExecutionPipeline(List<ToolExecutionInterceptor> policies) { this.policies = List.copyOf(policies); }

  public CompletionStage<ToolCallPlan.Prepared> prepare(ToolInvocation invocation, RuntimeTool tool,
      BooleanSupplier available) {
    CompletionStage<ToolExecutionResult> early = CompletableFuture.completedFuture(null);
    for (var policy : policies) {
      early = early.thenCompose(previous -> {
        if (previous != null) return CompletableFuture.completedFuture(previous);
        if (invocation.cancellation().isCancelled()) return CompletableFuture.completedFuture(error("TOOL_ABORTED_BEFORE_DISPATCH", "已取消，工具未启动"));
        try {
          return policy.before(invocation).thenApply(decision -> {
            Objects.requireNonNull(decision);
            return decision.allowed() ? null : error("TOOL_EXECUTION_DENIED", decision.reason());
          });
        } catch (RuntimeException failure) { return CompletableFuture.failedFuture(failure); }
      });
    }
    return early.handle((result, failure) -> {
      rethrowFatal(failure);
      ToolExecutionResult pre = failure == null ? result : error("TOOL_PRE_INTERCEPTOR_FAILED", "执行前策略失败，工具未启动");
      return new ToolCallPlan.Prepared() {
        private final AtomicBoolean dispatched = new AtomicBoolean();
        private final AtomicBoolean completed = new AtomicBoolean();
        private volatile boolean invoked;
        public CompletionStage<ToolExecutionResult> dispatch() {
          if (!dispatched.compareAndSet(false, true)) return CompletableFuture.failedFuture(new IllegalStateException("already dispatched"));
          if (pre != null) return CompletableFuture.completedFuture(pre);
          try {
            if (invocation.cancellation().isCancelled()) return CompletableFuture.completedFuture(error("TOOL_ABORTED_BEFORE_DISPATCH", "已取消，工具未启动"));
            if (!available.getAsBoolean()) return CompletableFuture.completedFuture(error("TOOL_NOT_ALLOWED", "工具已停用、被替换或权限已变化"));
            long timeout = tool.timeoutMs(invocation.arguments());
            return ToolTimeoutPolicy.execute(timeout, invocation.cancellation(), token -> {
              if (token.isCancelled()) return CompletableFuture.completedFuture(error("TOOL_ABORTED_BEFORE_DISPATCH", "已取消，工具未启动"));
              invoked = true;
              CompletionStage<ToolExecutionResult> call;
              try { call = Objects.requireNonNull(tool.execute(invocation.call().id(), invocation.arguments(), invocation.context(), token)); }
              catch (RuntimeException e) { call = CompletableFuture.failedFuture(e); }
              return call.handle((value, thrown) -> {
                rethrowFatal(thrown);
                return thrown == null && value != null ? value : error("TOOL_OUTCOME_UNKNOWN", "工具结果无法确认，请先核实，不得自动重试写入");
              });
            });
          } catch (RuntimeException e) {
            return CompletableFuture.completedFuture(error(invoked ? "TOOL_OUTCOME_UNKNOWN" : "TOOL_PRE_INTERCEPTOR_FAILED", "调用未能正常结算，请先核实"));
          }
        }
        public CompletionStage<ToolExecutionResult> complete(ToolExecutionResult raw) {
          if (!completed.compareAndSet(false, true)) return CompletableFuture.failedFuture(new IllegalStateException("already completed"));
          CompletionStage<ToolExecutionResult> chain = CompletableFuture.completedFuture(raw);
          AtomicBoolean postHalted = new AtomicBoolean();
          for (var policy : policies) chain = chain.thenCompose(current -> {
            if (postHalted.get()) return CompletableFuture.completedFuture(current);
            try {
              return policy.after(invocation, current).handle((decision, failure) -> {
                rethrowFatal(failure);
                if (failure != null || decision == null) { postHalted.set(true); return error("TOOL_OUTCOME_UNKNOWN".equals(current.errorCode())
                    ? current.errorCode() : "TOOL_POST_INTERCEPTOR_FAILED", invoked ? "执行后处理失败，操作可能生效，请先核实" : "结果处理失败，工具未启动"); }
                if (decision.blocked()) { postHalted.set(true); return error(current.isError() ? current.errorCode() : "TOOL_RESULT_BLOCKED", "结果被后置策略拦截，已经发生的操作不会回滚"); }
                return new ToolExecutionResult(decision.content() == null ? current.content() : decision.content(),
                    current.isError(), current.errorCode(), current.additionalContexts(), current.concludesTurn());
              });
            } catch (RuntimeException e) { postHalted.set(true); return CompletableFuture.completedFuture(error("TOOL_OUTCOME_UNKNOWN".equals(current.errorCode())
                ? current.errorCode() : "TOOL_POST_INTERCEPTOR_FAILED", "结果处理失败，操作可能生效，请先核实")); }
          });
          return chain.thenApply(result -> {
            if (invocation.cancellation().isCancelled() && !result.isError()) return error("TOOL_ABORTED", "调用取消，已发生的操作不会回滚");
            if (!result.isError()) return result;
            var content = new java.util.ArrayList<com.labelhub.agent.zfr.runtime.llm.ContentBlock>();
            content.add(new com.labelhub.agent.zfr.runtime.llm.TextBlock(result.errorCode() + ":"));
            content.addAll(result.content());
            return new ToolExecutionResult(content, true, result.errorCode(), result.additionalContexts(), false);
          });
        }
      };
    });
  }
  private static ToolExecutionResult error(String code, String message) { return ToolExecutionResult.failure(code, code + ": " + message); }
  private static void rethrowFatal(Throwable failure) {
    while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
    if (failure instanceof Error fatal) throw fatal;
  }
}
