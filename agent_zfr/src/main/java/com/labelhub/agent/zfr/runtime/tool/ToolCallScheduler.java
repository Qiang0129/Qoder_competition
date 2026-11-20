package com.labelhub.agent.zfr.runtime.tool;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

/** 有界分组调度：独占调用构成屏障，准备与完成都按模型顺序执行。 */
public final class ToolCallScheduler {
  private final int parallelism;
  public ToolCallScheduler(int parallelism) {
    if (parallelism < 1 || parallelism > 16) throw new IllegalArgumentException("parallelism must be 1..16");
    this.parallelism = parallelism;
  }
  public List<ToolExecutionResult> execute(List<ToolCallBlock> calls,
      Function<ToolCallBlock, ToolCallPlan> planner, CancellationToken cancellation,
      Consumer<ToolCallBlock> onStart, BiConsumer<ToolCallBlock, ToolExecutionResult> onComplete) {
    List<ToolExecutionResult> results = new ArrayList<>();
    ExecutorService workers = Executors.newFixedThreadPool(parallelism, r -> {
      Thread t = new Thread(r, "tool-dispatch"); t.setDaemon(true); return t;
    });
    boolean stopped = false;
    try {
      for (int next = 0; next < calls.size();) {
        if (stopped || cancellation.isCancelled()) {
          var result = error(stopped ? "TOOL_NOT_DISPATCHED" : "TOOL_ABORTED_BEFORE_DISPATCH");
          onComplete.accept(calls.get(next++), result); results.add(result); continue;
        }
        List<ToolCallPlan.Prepared> prepared = new ArrayList<>();
        List<CompletableFuture<ToolExecutionResult>> running = new ArrayList<>();
        int begin = next;
        ToolCallPlan first = plan(planner, calls.get(next));
        // 以小批次排空保证结算顺序；不让独占工具与前后任何执行体重叠。
        while (next < calls.size() && prepared.size() < parallelism && !cancellation.isCancelled()) {
          ToolCallBlock call = calls.get(next);
          ToolCallPlan plan = next == begin ? first : plan(planner, call);
          if (next > begin && (!first.concurrent() || !plan.concurrent())) break;
          ToolCallPlan.Prepared p;
          try { p = plan.prepare().get().toCompletableFuture().join(); }
          catch (RuntimeException failure) {
            Throwable cause = unwrap(failure);
            if (cause instanceof Error fatal) throw fatal;
            p = ToolCallPlan.exclusive(() -> CompletableFuture.completedFuture(error("TOOL_PRE_INTERCEPTOR_FAILED")))
                .prepare().get().toCompletableFuture().join();
          }
          prepared.add(p);
          next++;
          if (!first.concurrent()) break;
        }
        Throwable fatal = null;
        for (int i = 0; i < prepared.size(); i++) {
          ToolCallBlock call = calls.get(begin + i);
          try { onStart.accept(call); }
          catch (RuntimeException | Error failure) { fatal = failure; stopped = true; }
          ToolCallPlan.Prepared task = prepared.get(i);
          if (stopped || cancellation.isCancelled()) {
            running.add(CompletableFuture.completedFuture(error("TOOL_ABORTED_BEFORE_DISPATCH")));
          } else {
            running.add(CompletableFuture.supplyAsync(() -> {
              try { return Objects.requireNonNull(task.dispatch().toCompletableFuture().join()); }
              catch (RuntimeException failure) {
                Throwable cause = unwrap(failure);
                if (cause instanceof Error error) throw error;
                return error("TOOL_OUTCOME_UNKNOWN");
              }
            }, workers));
          }
        }
        // 任何执行失败都必须先排空，防止日志结束后仍有工具在后台写入。
        for (int i = 0; i < running.size(); i++) {
          ToolExecutionResult result;
          try { result = running.get(i).join(); }
          catch (CompletionException failure) {
            Throwable cause = unwrap(failure);
            if (cause instanceof Error) fatal = cause;
            result = error("TOOL_OUTCOME_UNKNOWN");
          }
          try { result = Objects.requireNonNull(prepared.get(i).complete(result).toCompletableFuture().join()); }
          catch (RuntimeException | Error failure) {
            Throwable cause = unwrap(failure);
            if (cause instanceof Error) fatal = cause;
            result = error("TOOL_OUTCOME_UNKNOWN".equals(result.errorCode()) ? result.errorCode() : "TOOL_POST_INTERCEPTOR_FAILED");
          }
          stopped |= uncertain(result);
          results.add(result);
          try { onComplete.accept(calls.get(begin + i), result); }
          catch (RuntimeException | Error failure) { fatal = failure; stopped = true; }
        }
        if (fatal instanceof Error error) throw error;
        if (fatal instanceof RuntimeException failure) throw failure;
      }
      return List.copyOf(results);
    } finally {
      workers.shutdown();
      boolean interrupted = false;
      while (!workers.isTerminated()) {
        try { workers.awaitTermination(1, TimeUnit.SECONDS); }
        catch (InterruptedException e) { interrupted = true; }
      }
      if (interrupted) Thread.currentThread().interrupt();
    }
  }
  private static ToolCallPlan plan(Function<ToolCallBlock, ToolCallPlan> planner, ToolCallBlock call) {
    try { return Objects.requireNonNull(planner.apply(call)); }
    catch (RuntimeException failure) {
      Throwable cause = unwrap(failure);
      if (cause instanceof Error fatal) throw fatal;
      return ToolCallPlan.exclusive(() -> CompletableFuture.completedFuture(error("TOOL_PRE_INTERCEPTOR_FAILED")));
    }
  }
  private static Throwable unwrap(Throwable failure) {
    while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
    return failure;
  }
  public static boolean uncertain(ToolExecutionResult result) {
    return "TOOL_OUTCOME_UNKNOWN".equals(result.errorCode()) || "TOOL_POST_INTERCEPTOR_FAILED".equals(result.errorCode());
  }
  private static ToolExecutionResult error(String code) {
    return ToolExecutionResult.failure(code, code + ": 调用已停止或无法确认，请核实，勿自动重试写入。");
  }
}
