package com.labelhub.agent.zfr.runtime.tool;
import com.labelhub.agent.zfr.runtime.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import java.util.*;
import java.util.concurrent.CompletionStage;
/** 仅由 Loop 在安全边界整体替换；同一工具组始终使用同一份快照。 */
public final class RefreshingToolRuntime implements IToolRuntimePort, AutoCloseable {
  private IToolRuntimePort delegate;
  public RefreshingToolRuntime(IToolRuntimePort initial) { delegate = Objects.requireNonNull(initial); }
  public void replace(IToolRuntimePort next) { var previous = delegate; delegate = Objects.requireNonNull(next); close(previous); }
  public List<ToolSchema> schemas(ToolExecutionContext context) { return delegate.schemas(context); }
  public CompletionStage<ToolExecutionResult> execute(ToolCallBlock call, ToolExecutionContext context, CancellationToken token) { return delegate.execute(call, context, token); }
  public ToolCallPlan plan(ToolCallBlock call, ToolExecutionContext context, CancellationToken token) { return delegate.plan(call, context, token); }
  public void close() { close(delegate); }
  private static void close(IToolRuntimePort value) {
    if (value instanceof AutoCloseable resource) try { resource.close(); }
    catch (Exception failed) { throw new IllegalStateException("Tool runtime cleanup failed", failed); }
  }
}
