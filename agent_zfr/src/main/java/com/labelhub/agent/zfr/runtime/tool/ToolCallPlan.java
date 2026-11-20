package com.labelhub.agent.zfr.runtime.tool;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Supplier;

/** 串行准备、可并发执行、按模型顺序结算；原工具身份由准备阶段捕获。 */
public record ToolCallPlan(boolean concurrent, Supplier<CompletionStage<Prepared>> prepare) {
  public ToolCallPlan { Objects.requireNonNull(prepare); }

  public interface Prepared {
    CompletionStage<ToolExecutionResult> dispatch();
    default CompletionStage<ToolExecutionResult> complete(ToolExecutionResult result) {
      return CompletableFuture.completedFuture(result);
    }
  }

  public static ToolCallPlan exclusive(Supplier<CompletionStage<ToolExecutionResult>> action) {
    return new ToolCallPlan(false, () -> CompletableFuture.completedFuture(new Prepared() {
      public CompletionStage<ToolExecutionResult> dispatch() { return action.get(); }
    }));
  }

  public CompletionStage<ToolExecutionResult> execute() {
    return prepare.get().thenCompose(p -> p.dispatch().thenCompose(p::complete));
  }
}
