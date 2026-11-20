package com.labelhub.agent.zfr.runtime;

import com.fasterxml.jackson.databind.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.session.*;
import com.labelhub.agent.zfr.runtime.tool.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ReactLoopToolSettlementTest {
  @Test void cancellationLeavesPairedResultsAndDoesNotStartLaterWrite() { verifySettlement(true); }
  @Test void unknownOutcomeStopsTurnWithPairedResultsAndNoAutomaticRetry() { verifySettlement(false); }

  private void verifySettlement(boolean cancel) {
    var source = new CancellationSource(); var session = new SessionLog("session");
    var writes = new AtomicInteger(); var modelCalls = new AtomicInteger();
    var mapper = new ObjectMapper();
    RuntimeTool first = tool("first", mapper, () -> {
      if (cancel) source.cancel();
      return cancel ? ToolExecutionResult.success(List.of(new TextBlock("settled")))
          : ToolExecutionResult.failure("TOOL_OUTCOME_UNKNOWN", "verify outcome");
    });
    RuntimeTool write = tool("write", mapper, () -> {
      writes.incrementAndGet(); return ToolExecutionResult.success(List.of(new TextBlock("written")));
    });
    ILlmRuntimePort model = (request, token) -> subscriber -> subscriber.onSubscribe(new Flow.Subscription() {
      boolean sent;
      public void request(long n) {
        if (sent) return; sent = true; modelCalls.incrementAndGet();
        subscriber.onNext(new StreamChunk.BlockEnd(0, new ToolCallBlock("call-1", "first", "{}")));
        subscriber.onNext(new StreamChunk.BlockEnd(1, new ToolCallBlock("call-2", "write", "{}")));
        subscriber.onNext(new StreamChunk.Finish(new FinishReason.ToolCalls()));
        subscriber.onComplete();
      }
      public void cancel() { sent = true; }
    });
    var agent = new ReactLoopAgent("main", "7", new ReactLoopOptions("test", "test", null, null, 100, List.of(), 3),
        session, model, new DefaultToolRuntime(new InMemoryToolRegistry(List.of(first, write)), mapper));
    var reason = agent.runTurn(new Message.User("user", List.of(new TextBlock("check")), new MessageSource.User()), source.token());
    if (cancel) assertThat(reason).isInstanceOf(TurnEndReason.Aborted.class);
    else assertThat(reason).isInstanceOf(TurnEndReason.Error.class);
    assertThat(writes).hasValue(0); assertThat(modelCalls).hasValue(1);
    var results = session.events().stream().filter(e -> e.data() instanceof SessionEventData.ToolResult)
        .map(e -> ((SessionEventData.ToolResult)e.data()).message()).toList();
    assertThat(results).extracting(Message.ToolResult::toolCallId).containsExactly("call-1", "call-2");
    assertThat(results).allMatch(Message.ToolResult::isError);
    assertThat(session.events().get(session.size() - 1).data()).isInstanceOf(SessionEventData.TurnEnd.class);
  }
  private RuntimeTool tool(String name, ObjectMapper mapper, java.util.function.Supplier<ToolExecutionResult> work) {
    return new RuntimeTool() {
      public ToolSchema schema() { return new ToolSchema(name, name, mapper.createObjectNode()); }
      public boolean isAvailable(ToolExecutionContext context) { return true; }
      public void validateArguments(JsonNode args) {}
      public CompletionStage<ToolExecutionResult> execute(String id, JsonNode args, ToolExecutionContext context, CancellationToken token) {
        return CompletableFuture.completedFuture(work.get());
      }
    };
  }
}
