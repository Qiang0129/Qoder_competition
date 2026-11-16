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

  public BoundedToolRuntime(IToolRuntimePort delegate, ToolCallBudget budget) {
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
    if (!budget.tryAcquire()) {
      return CompletableFuture.completedFuture(ToolExecutionResult.failure(
          "TOOL_BUDGET_EXCEEDED",
          "TOOL_BUDGET_EXCEEDED: 本次子任务的工具调用预算已用完，"
              + "请基于已有信息立即提交结论"
      ));
    }

    return delegate.execute(call, context, cancellation);
  }
}
