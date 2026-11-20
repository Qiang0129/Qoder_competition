package com.labelhub.agent.zfr.runtime.tool;

import com.fasterxml.jackson.databind.*;
import com.labelhub.agent.zfr.runtime.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.tool.intercept.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;

class ToolRuntimeTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final ToolExecutionContext context = new ToolExecutionContext("main", "7", "session", 1, 1);
  private final CancellationSource source = new CancellationSource();
  private ToolCallBlock call(String name) { return new ToolCallBlock(name, name, "{}"); }
  private ToolExecutionResult ok() { return ToolExecutionResult.success(List.of(new TextBlock("ok"))); }
  private RuntimeTool tool(String name, boolean safe, java.util.function.Supplier<CompletionStage<ToolExecutionResult>> body) {
    return new RuntimeTool() {
      public ToolSchema schema() { return new ToolSchema(name, name, mapper.createObjectNode()); }
      public boolean isAvailable(ToolExecutionContext c) { return true; }
      public void validateArguments(JsonNode args) {}
      public boolean isConcurrencySafe(JsonNode args) { return safe; }
      public CompletionStage<ToolExecutionResult> execute(String id, JsonNode args, ToolExecutionContext c, CancellationToken token) { return body.get(); }
    };
  }

  @Test void prePolicyDeniesBeforeDispatchAndDoesNotExposeMutableArguments() {
    AtomicInteger calls = new AtomicInteger();
    var registry = new InMemoryToolRegistry(List.of(tool("read", true, () -> { calls.incrementAndGet(); return CompletableFuture.completedFuture(ok()); })));
    var policy = new ToolExecutionInterceptor() {
      public CompletionStage<Before> before(ToolInvocation i) {
        ((com.fasterxml.jackson.databind.node.ObjectNode)i.arguments()).put("mutated", true);
        assertThat(i.arguments().has("mutated")).isFalse();
        return CompletableFuture.completedFuture(Before.deny("blocked"));
      }
    };
    var runtime = new DefaultToolRuntime(registry, mapper, ToolAccessPolicy.ALLOW_ALL, List.of(policy));
    assertThat(runtime.execute(call("read"), context, source.token()).toCompletableFuture().join().errorCode()).isEqualTo("TOOL_EXECUTION_DENIED");
    assertThat(calls).hasValue(0);
  }

  @Test void replacedToolCannotExecutePreviouslyCapturedPlan() {
    var registry = new InMemoryToolRegistry();
    var registration = registry.register(tool("read", true, () -> CompletableFuture.completedFuture(ok())));
    var runtime = new DefaultToolRuntime(registry, mapper);
    var captured = runtime.plan(call("read"), context, source.token());
    registration.close();
    registry.register(tool("read", true, () -> { throw new AssertionError("replacement executed"); }));
    assertThat(captured.execute().toCompletableFuture().join().errorCode()).isEqualTo("TOOL_NOT_ALLOWED");
  }

  @Test void afterCannotTurnFailureIntoSuccessAndSyncFailureIsUnknown() {
    var policy = new ToolExecutionInterceptor() {
      public CompletionStage<After> after(ToolInvocation i, ToolExecutionResult r) {
        return CompletableFuture.completedFuture(After.replace(List.of(new TextBlock("redacted"))));
      }
    };
    var runtime = new DefaultToolRuntime(new InMemoryToolRegistry(List.of(tool("write", false,
        () -> { throw new IllegalStateException("possibly written"); }))), mapper, ToolAccessPolicy.ALLOW_ALL, List.of(policy));
    var result = runtime.execute(call("write"), context, source.token()).toCompletableFuture().join();
    assertThat(result.isError()).isTrue();
    assertThat(result.errorCode()).isEqualTo("TOOL_OUTCOME_UNKNOWN");
    assertThat(result.content().get(0)).isEqualTo(new TextBlock("TOOL_OUTCOME_UNKNOWN:"));
  }

  @Test void deadlineRequestsCancellationButWaitsForRealSettlement() throws Exception {
    CountDownLatch cancelled = new CountDownLatch(1);
    CompletableFuture<ToolExecutionResult> work = new CompletableFuture<>();
    var execution = ToolTimeoutPolicy.execute(20, source.token(), token -> {
      token.onCancel(cancelled::countDown); return work;
    }).toCompletableFuture();
    assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
    assertThat(execution.isDone()).isFalse();
    work.complete(ok());
    assertThat(execution.get(2, TimeUnit.SECONDS).errorCode()).isEqualTo("TOOL_TIMEOUT");
  }

  @Test void unknownOutcomeSurvivesDeadline() throws Exception {
    CountDownLatch cancelled = new CountDownLatch(1);
    CompletableFuture<ToolExecutionResult> work = new CompletableFuture<>();
    var execution = ToolTimeoutPolicy.execute(20, source.token(), token -> { token.onCancel(cancelled::countDown); return work; });
    assertThat(cancelled.await(2, TimeUnit.SECONDS)).isTrue();
    work.complete(ToolExecutionResult.failure("TOOL_OUTCOME_UNKNOWN", "unknown"));
    assertThat(execution.toCompletableFuture().join().errorCode()).isEqualTo("TOOL_OUTCOME_UNKNOWN");
  }

  @Test void safeReadsOverlapButWriteIsAnExclusiveBarrierAndAfterIsOrdered() {
    CountDownLatch entered = new CountDownLatch(2);
    AtomicInteger active = new AtomicInteger();
    List<String> after = new CopyOnWriteArrayList<>();
    var read = (java.util.function.Supplier<CompletionStage<ToolExecutionResult>>) () -> {
      active.incrementAndGet(); entered.countDown();
      try { assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue(); }
      catch (InterruptedException e) { throw new IllegalStateException(e); }
      active.decrementAndGet(); return CompletableFuture.completedFuture(ok());
    };
    var policy = new ToolExecutionInterceptor() {
      public CompletionStage<After> after(ToolInvocation i, ToolExecutionResult r) { after.add(i.call().name()); return CompletableFuture.completedFuture(After.keep()); }
    };
    var runtime = new DefaultToolRuntime(new InMemoryToolRegistry(List.of(tool("a", true, read), tool("b", true, read),
        tool("write", false, () -> { assertThat(active).hasValue(0); assertThat(after).containsExactly("a", "b"); return CompletableFuture.completedFuture(ok()); }))),
        mapper, ToolAccessPolicy.ALLOW_ALL, List.of(policy));
    var results = new ToolCallScheduler(2).execute(List.of(call("a"), call("b"), call("write")),
        c -> runtime.plan(c, context, source.token()), source.token(), c -> {}, (c, r) -> {});
    assertThat(results).hasSize(3).allMatch(r -> !r.isError());
    assertThat(after).containsExactly("a", "b", "write");
  }

  @Test void unknownOutcomeStopsFollowingWriteAndPreservesOneResultPerCall() {
    AtomicInteger writes = new AtomicInteger();
    var runtime = new DefaultToolRuntime(new InMemoryToolRegistry(List.of(
        tool("first", false, () -> CompletableFuture.completedFuture(ToolExecutionResult.failure("TOOL_OUTCOME_UNKNOWN", "unknown"))),
        tool("write", false, () -> { writes.incrementAndGet(); return CompletableFuture.completedFuture(ok()); }))), mapper);
    var results = new ToolCallScheduler(2).execute(List.of(call("first"), call("write")),
        c -> runtime.plan(c, context, source.token()), source.token(), c -> {}, (c, r) -> {});
    assertThat(results).hasSize(2);
    assertThat(results.get(1).errorCode()).isEqualTo("TOOL_NOT_DISPATCHED");
    assertThat(writes).hasValue(0);
  }
  @Test void afterRunsBeforeResultSpillingAndOnlySanitizedTextIsSaved() {
    var store = org.mockito.Mockito.mock(com.labelhub.agent.zfr.runtime.tool.output.IToolOutputStore.class);
    String sanitized = "sanitized".repeat(1000);
    org.mockito.Mockito.when(store.saveText(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString()))
        .thenReturn(new com.labelhub.agent.zfr.runtime.tool.output.IToolOutputStore.Reference("output-id", sanitized.length(), sanitized.length()));
    var policy = new ToolExecutionInterceptor() {
      public CompletionStage<After> after(ToolInvocation invocation, ToolExecutionResult result) {
        return CompletableFuture.completedFuture(After.replace(List.of(new TextBlock(sanitized))));
      }
    };
    var runtime = new DefaultToolRuntime(new InMemoryToolRegistry(List.of(tool("read", true,
        () -> CompletableFuture.completedFuture(ToolExecutionResult.success(List.of(new TextBlock("private".repeat(2000)))))))),
        mapper, ToolAccessPolicy.ALLOW_ALL, List.of(policy));
    var retained = new com.labelhub.agent.zfr.runtime.tool.output.ToolResultSizePolicy(runtime, store,
        new com.labelhub.agent.zfr.runtime.context.TokenEstimator(), 512);
    var results = new ToolCallScheduler(2).execute(List.of(call("read")), c -> retained.plan(c, context, source.token()),
        source.token(), c -> {}, (c, r) -> {});
    org.mockito.Mockito.verify(store).saveText("session", "read", "read", sanitized);
    assertThat(((TextBlock) results.get(0).content().get(0)).text()).contains("output-id").doesNotContain("private");
  }

  @Test void boundedWrapperPreservesParallelPlansAndAllowsTerminalFindingsAfterBudget() {
    var runtime = new DefaultToolRuntime(new InMemoryToolRegistry(List.of(tool("read", true,
        () -> CompletableFuture.completedFuture(ok())), tool("submit", false, () -> CompletableFuture.completedFuture(ok())))), mapper);
    var bounded = new BoundedToolRuntime(runtime, () -> false, call -> call.name().equals("submit"));
    assertThat(bounded.plan(call("read"), context, source.token()).concurrent()).isTrue();
    assertThat(bounded.execute(call("read"), context, source.token()).toCompletableFuture().join().errorCode()).isEqualTo("TOOL_BUDGET_EXCEEDED");
    assertThat(bounded.execute(call("submit"), context, source.token()).toCompletableFuture().join().isError()).isFalse();
  }

  @Test void callbackFailureStillSettlesAndReportsAlreadyRunningCalls() {
    var dispatched = new CountDownLatch(2);
    var work = (java.util.function.Supplier<CompletionStage<ToolExecutionResult>>) () -> {
      dispatched.countDown();
      try { assertThat(dispatched.await(2, TimeUnit.SECONDS)).isTrue(); }
      catch (InterruptedException e) { throw new IllegalStateException(e); }
      return CompletableFuture.completedFuture(ok());
    };
    var runtime = new DefaultToolRuntime(new InMemoryToolRegistry(List.of(tool("a", true, work), tool("b", true, work))), mapper);
    List<String> reported = new ArrayList<>();
    assertThatThrownBy(() -> new ToolCallScheduler(2).execute(List.of(call("a"), call("b")),
        c -> runtime.plan(c, context, source.token()), source.token(), c -> {}, (c, r) -> {
          reported.add(c.id()); if (c.id().equals("a")) throw new IllegalStateException("listener failed");
        })).hasMessageContaining("listener failed");
    assertThat(reported).containsExactly("a", "b");
  }

}
