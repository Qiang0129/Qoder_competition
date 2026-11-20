package com.labelhub.agent.zfr.runtime.tool;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.IToolRuntimePort;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 带调用预算的工具运行层装饰器。
 *
 * 只拦截已经通过权限与参数检查的派发：预算耗尽后返回普通失败结果，
 * 让模型看到明确的 TOOL_BUDGET_EXCEEDED，而不是把异常抛给循环。
 */
public final class BoundedToolRuntime implements IToolRuntimePort {

  private final IToolRuntimePort delegate;
  private final ToolCallBudget budget;
  private final java.util.function.Predicate<ToolCallBlock> exempt;

  public BoundedToolRuntime(IToolRuntimePort delegate, ToolCallBudget budget) {
    this(delegate, budget, call -> false);
  }

  public BoundedToolRuntime(IToolRuntimePort delegate, ToolCallBudget budget, java.util.function.Predicate<ToolCallBlock> exempt) {
    this.exempt = Objects.requireNonNull(exempt, "exempt");
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.budget = Objects.requireNonNull(budget, "budget");
  }

  @Override
  public List<ToolSchema> schemas(ToolExecutionContext context) {
    return delegate.schemas(context);
  }

  @Override
  public CompletionStage<ToolExecutionResult> execute(
      ToolCallBlock call,
      ToolExecutionContext context,
      CancellationToken cancellation
  ) {
    return plan(call, context, cancellation).execute();
  }

  @Override
  public ToolCallPlan plan(ToolCallBlock call, ToolExecutionContext context, CancellationToken cancellation) {
    ToolCallPlan plan = delegate.plan(call, context, cancellation);
    return new ToolCallPlan(plan.concurrent(), () -> plan.prepare().get().thenApply(prepared -> new ToolCallPlan.Prepared() {
      public CompletionStage<ToolExecutionResult> dispatch() {
        if (cancellation.isCancelled()) return CompletableFuture.completedFuture(
            ToolExecutionResult.failure("TOOL_ABORTED_BEFORE_DISPATCH", "工具尚未启动，已取消"));
        if (!exempt.test(call) && !budget.tryAcquire()) return CompletableFuture.completedFuture(
            ToolExecutionResult.failure("TOOL_BUDGET_EXCEEDED", "工具预算耗尽，请根据已有信息提交结论"));
        return prepared.dispatch();
      }
      public CompletionStage<ToolExecutionResult> complete(ToolExecutionResult result) { return prepared.complete(result); }
    }));
  }
}
