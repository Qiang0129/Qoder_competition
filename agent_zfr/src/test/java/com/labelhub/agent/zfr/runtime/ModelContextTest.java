package com.labelhub.agent.zfr.runtime;
import com.fasterxml.jackson.databind.*;
import com.labelhub.agent.zfr.runtime.context.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.session.*;
import com.labelhub.agent.zfr.runtime.tool.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;

class ModelContextTest {
  @Test void refreshesBetweenPairedGroupsAndFinalNoticeTriggersAnotherModelRequest() {
    var log = new SessionLog("s"); var mapper = new ObjectMapper();
    var generation = new AtomicInteger(); var calls = new AtomicInteger(); var seen = new ArrayList<Integer>();
    java.util.function.IntFunction<IToolRuntimePort> factory = version -> {
      RuntimeTool read = new RuntimeTool() {
        public ToolSchema schema() { return new ToolSchema("read", "read", mapper.createObjectNode()); }
        public boolean isAvailable(ToolExecutionContext context) { return true; }
        public void validateArguments(JsonNode args) {}
        public CompletionStage<ToolExecutionResult> execute(String id, JsonNode args, ToolExecutionContext context, CancellationToken token) {
          seen.add(version); return CompletableFuture.completedFuture(ToolExecutionResult.success(List.of(new TextBlock("ok"))));
        }
      };
      return new DefaultToolRuntime(new InMemoryToolRegistry(List.of(read)), mapper);
    };
    try (var tools = new RefreshingToolRuntime(factory.apply(0))) {
      var hook = new ModelContextContributor() {
        boolean notified;
        public void contribute(SessionLog session, ToolExecutionContext context, CancellationToken token) {
          if (generation.get() > 0) {
            assertThat(session.events().stream().filter(e -> e.data() instanceof SessionEventData.ToolResult)).hasSize(2);
          }
          tools.replace(factory.apply(generation.incrementAndGet()));
        }
        public boolean beforeTurnEnd(SessionLog session, ToolExecutionContext context, CancellationToken token) {
          if (notified) return false;
          notified = true;
          session.append(new SessionEventData.SubagentNotice(context.turn(), context.step(), "child", 1, "spec", "completed", "evidence"));
          return true;
        }
      };
      ILlmRuntimePort model = (request, token) -> subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
        boolean sent;
        public void request(long n) {
          if (sent) return; sent = true; int call = calls.incrementAndGet();
          if (call == 1) {
            subscriber.onNext(new StreamChunk.BlockEnd(0, new ToolCallBlock("a", "read", "{}")));
            subscriber.onNext(new StreamChunk.BlockEnd(1, new ToolCallBlock("b", "read", "{}")));
            subscriber.onNext(new StreamChunk.Finish(new FinishReason.ToolCalls()));
          } else {
            if (call == 3) assertThat(request.messages().toString()).contains("evidence");
            subscriber.onNext(new StreamChunk.BlockEnd(0, new TextBlock("answer")));
            subscriber.onNext(new StreamChunk.Finish(new FinishReason.Stop()));
          }
          subscriber.onComplete();
        }
        public void cancel() { sent = true; }
      });
      var agent = new ReactLoopAgent("main", "7", new ReactLoopOptions("test", "test", null, null, 100, List.of(), 4), log, model, tools);
      agent.contexts(new ModelContextRegistry().add(hook));
      var result = agent.runTurn(new Message.User("u", List.of(new TextBlock("check")), new MessageSource.User()), new CancellationSource().token());
      assertThat(result).isInstanceOf(TurnEndReason.Completed.class);
      assertThat(seen).containsExactly(1, 1);
      assertThat(calls).hasValue(3);
    }
  }
  @Test void failedRefreshStopsBeforeModelOrToolsRun() {
    var mapper = new ObjectMapper(); var calls = new AtomicInteger();
    ILlmRuntimePort model = (request, token) -> { calls.incrementAndGet(); throw new AssertionError("must not reach model"); };
    var agent = new ReactLoopAgent("main", "7", new ReactLoopOptions("test", "test", null, null, 100, List.of(), 2),
        new SessionLog("s"), model, new DefaultToolRuntime(new InMemoryToolRegistry(List.of()), mapper));
    agent.contexts(new ModelContextRegistry().add((log, context, token) -> { throw new IllegalStateException("refresh rejected"); }));
    assertThat(agent.runTurn(new Message.User("u", List.of(new TextBlock("check")), new MessageSource.User()), new CancellationSource().token()))
        .isInstanceOf(TurnEndReason.Error.class);
    assertThat(calls).hasValue(0);
  }
}
