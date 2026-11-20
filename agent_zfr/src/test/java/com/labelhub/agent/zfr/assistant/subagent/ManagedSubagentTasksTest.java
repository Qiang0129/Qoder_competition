package com.labelhub.agent.zfr.assistant.subagent;

import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.permission.*;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.runtime.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.session.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class ManagedSubagentTasksTest {
  private AssignmentSnapshot snapshot(String assignment) {
    var snapshot = mock(AssignmentSnapshot.class);
    when(snapshot.assignmentId()).thenReturn(assignment);
    when(snapshot.itemId()).thenReturn("2"); return snapshot;
  }
  private AssistantToolScope scope() { return AssistantToolScope.main("chat", AssistantPermissionPolicy.of(List.of("read", "review", "propose"))); }
  private ManagedSubagentTasks.ToolPosition position() { return new ManagedSubagentTasks.ToolPosition(1, 1); }

  @Test void continuesSameSessionReportsUsageOncePerActivationAndRejectsOtherOwner() {
    var runner = mock(AssistantSubagentService.class);
    var config = new AgentZfrProperties();
    when(runner.runManaged(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
      AssistantToolScope narrowed = invocation.getArgument(3);
      assertThat(narrowed.allows("propose_patches")).isFalse();
      assertThat(narrowed.allows("submit_findings")).isTrue();
      ManagedSubagentRun run = invocation.getArgument(7);
      return SubagentResult.failed(SubagentProfile.SPEC, "incomplete", "TEST", "checked", 1)
          .withUsage(run.sessionId, TokenUsageTotals.of(new TokenUsage(10L, 2L, 12L, null, null, null)));
    });
    try (var manager = new TasksClose(new ManagedSubagentTasks(runner, config))) {
      var tasks = manager.tasks;
      var parent = new SessionLog("parent"); var snapshot = snapshot("1"); var budget = new SubagentBudget(config.getZfr().getSubagents());
      var token = new CancellationSource().token();
      var spawned = tasks.spawn(parent, "7", snapshot, scope(), SubagentProfile.SPEC, "check", null, budget, token, position());
      var completed = tasks.waitFor(parent, "7", snapshot, scope(), spawned.taskId(), 2000, token, position());
      assertThat(completed.status()).isEqualTo("completed");
      tasks.waitFor(parent, "7", snapshot, scope(), spawned.taskId(), 0, token, position());
      assertThat(SessionTokenUsage.read(parent).subagents().inputTokens()).isEqualTo(10);
      assertThatThrownBy(() -> tasks.send(parent, "8", snapshot, scope(), spawned.taskId(), "steal", budget, token, position())).isInstanceOf(IllegalArgumentException.class);
      assertThatThrownBy(() -> tasks.cancel(parent, "7", snapshot("99"), scope(), spawned.taskId(), position())).isInstanceOf(IllegalArgumentException.class);
      tasks.send(parent, "7", snapshot, scope(), spawned.taskId(), "more evidence", budget, token, position());
      var continued = tasks.waitFor(parent, "7", snapshot, scope(), spawned.taskId(), 2000, token, position());
      assertThat(continued.sessionId()).isEqualTo(spawned.sessionId());
      assertThat(continued.activation()).isEqualTo(2);
      assertThat(SessionTokenUsage.read(parent).subagents().inputTokens()).isEqualTo(20);
    }
  }

  @Test void restartRestoresTaskAsInterruptedWithoutExecutingIt() {
    var runner = mock(AssistantSubagentService.class); var parent = new SessionLog("parent");
    parent.append(new SessionEventData.SubagentTask("task", "child", "spec", "running", 1, "1", "2", false, 8, 0));
    try (var manager = new TasksClose(new ManagedSubagentTasks(runner, new AgentZfrProperties()))) {
      var views = manager.tasks.list(parent, "7", snapshot("1"), scope(), position());
      assertThat(views).hasSize(1);
      assertThat(views.get(0).status()).isEqualTo("interrupted");
      verify(runner, never()).runManaged(any(), any(), any(), any(), any(), any(), any(), any());
    }
  }

  @Test void cancellationRemainsPendingUntilActualChildSettlementAndListIsAssignmentScoped() throws Exception {
    var runner = mock(AssistantSubagentService.class);
    var config = new AgentZfrProperties();
    var entered = new java.util.concurrent.CountDownLatch(1);
    var cancelled = new java.util.concurrent.CountDownLatch(1);
    var release = new java.util.concurrent.CountDownLatch(1);
    when(runner.runManaged(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
      CancellationToken token = invocation.getArgument(5);
      token.onCancel(cancelled::countDown); entered.countDown();
      assertThat(release.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      return SubagentResult.failed(SubagentProfile.SPEC, "error", "CANCELLED", "cancelled", 1);
    });
    try (var manager = new TasksClose(new ManagedSubagentTasks(runner, config))) {
      var parent = new SessionLog("parent"); var snapshot = snapshot("1"); var source = new CancellationSource();
      var task = manager.tasks.spawn(parent, "7", snapshot, scope(), SubagentProfile.SPEC, "check", null,
          new SubagentBudget(config.getZfr().getSubagents()), source.token(), position());
      assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      assertThat(manager.tasks.list(parent, "7", snapshot("99"), scope(), position())).isEmpty();
      assertThat(manager.tasks.cancel(parent, "7", snapshot, scope(), task.taskId(), position()).status()).isEqualTo("cancelling");
      assertThat(cancelled.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      assertThat(manager.tasks.waitFor(parent, "7", snapshot, scope(), task.taskId(), 0, source.token(), position()).status()).isEqualTo("cancelling");
      release.countDown();
      assertThat(manager.tasks.waitFor(parent, "7", snapshot, scope(), task.taskId(), 2000, source.token(), position()).status()).isEqualTo("cancelled");
    } finally { release.countDown(); }
  }

  @Test void storageReadFailureDoesNotLeakRunBudget() {
    var runner = mock(AssistantSubagentService.class); var config = new AgentZfrProperties();
    when(runner.storedSize(anyString())).thenThrow(new IllegalStateException("database unavailable"));
    var budget = new SubagentBudget(config.getZfr().getSubagents());
    try (var manager = new TasksClose(new ManagedSubagentTasks(runner, config))) {
      assertThatThrownBy(() -> manager.tasks.spawn(new SessionLog("parent"), "7", snapshot("1"), scope(), SubagentProfile.SPEC,
          "check", null, budget, new CancellationSource().token(), position())).hasMessageContaining("database unavailable");
      assertThat(budget.remainingRuns()).isEqualTo(budget.maxRunsPerTurn());
    }
  }

  @Test void spawnedChildStillReceivesParentCancellationAfterSpawnToolHasSettled() throws Exception {
    var runner = mock(AssistantSubagentService.class); var config = new AgentZfrProperties();
    var entered = new java.util.concurrent.CountDownLatch(1);
    var cancelled = new java.util.concurrent.CountDownLatch(1);
    when(runner.runManaged(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
      CancellationToken token = invocation.getArgument(5);
      token.onCancel(cancelled::countDown); entered.countDown();
      assertThat(cancelled.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      return SubagentResult.failed(SubagentProfile.SPEC, "error", "CANCELLED", "cancelled", 1);
    });
    var source = new CancellationSource();
    try (var manager = new TasksClose(new ManagedSubagentTasks(runner, config))) {
      var parent = new SessionLog("parent"); var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
      var tool = new com.labelhub.agent.zfr.assistant.tool.ManagedSubagentTool(manager.tasks, parent, snapshot("1"), "7", scope(),
          new SubagentBudget(config.getZfr().getSubagents()), mapper, false, source.token());
      var runtime = new com.labelhub.agent.zfr.runtime.tool.DefaultToolRuntime(new com.labelhub.agent.zfr.runtime.tool.InMemoryToolRegistry(List.of(tool)), mapper);
      var result = runtime.execute(new ToolCallBlock("spawn", "subagent", "{\"action\":\"spawn\",\"profile\":\"spec\",\"task\":\"check\"}"),
          new com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext("main", "7", "parent", 1, 1), source.token()).toCompletableFuture().join();
      assertThat(result.isError()).isFalse();
      assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      source.cancel();
      assertThat(cancelled.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
    } finally { source.cancel(); }
  }
  @Test void taskManifestRoundTripsThroughPersistentEventCodec() {
    var codec = new com.labelhub.agent.zfr.infrastructure.session.SessionEventCodec(new com.fasterxml.jackson.databind.ObjectMapper());
    var saved = new SessionEventData.SubagentTask("task", "child", "field", "running", 2, "1", "2", false, 8, 37);
    assertThat(codec.decode(saved.type(), codec.encode(saved))).isEqualTo(saved);
  }

  @Test void completionNoticesAreDurableDeduplicatedAndScopedPerActivation() {
    var runner = mock(AssistantSubagentService.class); var config = new AgentZfrProperties();
    when(runner.runManaged(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(i ->
        SubagentResult.failed(SubagentProfile.SPEC, "incomplete", "CHECKED", "review result", 1));
    var parent = new SessionLog("parent"); var snapshot = snapshot("1"); var token = new CancellationSource().token();
    try (var manager = new TasksClose(new ManagedSubagentTasks(runner, config))) {
      var budget = new SubagentBudget(config.getZfr().getSubagents());
      var task = manager.tasks.spawn(parent, "7", snapshot, scope(), SubagentProfile.SPEC, "check", null, budget, token, position());
      manager.tasks.waitFor(parent, "7", snapshot, scope(), task.taskId(), 2000, token, position());
      assertThat(manager.tasks.drainNotices(parent, "7", snapshot("99"), scope(), position())).isEmpty();
      assertThat(manager.tasks.drainNotices(parent, "8", snapshot, scope(), position())).isEmpty();
      var notices = manager.tasks.drainNotices(parent, "7", snapshot, scope(), position());
      assertThat(notices).hasSize(1);
      assertThat(manager.tasks.drainNotices(parent, "7", snapshot, scope(), position())).isEmpty();
      var notice = notices.get(0);
      var codec = new com.labelhub.agent.zfr.infrastructure.session.SessionEventCodec(new com.fasterxml.jackson.databind.ObjectMapper());
      assertThat(codec.decode(notice.type(), codec.encode(notice))).isEqualTo(notice);
      assertThat(SessionLog.deriveMessage(notice)).isInstanceOf(Message.User.class);
      manager.tasks.send(parent, "7", snapshot, scope(), task.taskId(), "continue", budget, token, position());
      manager.tasks.waitFor(parent, "7", snapshot, scope(), task.taskId(), 2000, token, position());
      assertThat(manager.tasks.drainNotices(parent, "7", snapshot, scope(), position())).singleElement()
          .extracting(SessionEventData.SubagentNotice::activation).isEqualTo(2);
    }
    try (var restored = new TasksClose(new ManagedSubagentTasks(runner, config))) {
      assertThat(restored.tasks.drainNotices(parent, "7", snapshot, scope(), position())).isEmpty();
    }
  }

  @Test void deliveredTaskDoesNotPreventBoundedWaitForAnotherRunningTask() throws Exception {
    var runner = mock(AssistantSubagentService.class); var config = new AgentZfrProperties();
    var entered = new java.util.concurrent.CountDownLatch(1); var release = new java.util.concurrent.CountDownLatch(1);
    when(runner.runManaged(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(invocation -> {
      if ("slow".equals(invocation.getArgument(6))) {
        entered.countDown(); assertThat(release.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      }
      return SubagentResult.failed(SubagentProfile.SPEC, "incomplete", "CHECKED", "result", 1);
    });
    try (var manager = new TasksClose(new ManagedSubagentTasks(runner, config))) {
      var parent = new SessionLog("parent"); var snapshot = snapshot("1"); var token = new CancellationSource().token();
      var budget = new SubagentBudget(config.getZfr().getSubagents());
      var fast = manager.tasks.spawn(parent, "7", snapshot, scope(), SubagentProfile.SPEC, "fast", null, budget, token, position());
      manager.tasks.waitFor(parent, "7", snapshot, scope(), fast.taskId(), 2000, token, position());
      assertThat(manager.tasks.drainNotices(parent, "7", snapshot, scope(), position())).hasSize(1);
      manager.tasks.spawn(parent, "7", snapshot, scope(), SubagentProfile.SPEC, "slow", null, budget, token, position());
      assertThat(entered.await(2, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
      assertThat(manager.tasks.awaitNotice(parent, "7", snapshot, token, 100)).isTrue();
      assertThat(manager.tasks.drainNotices(parent, "7", snapshot, scope(), position())).isEmpty();
    } finally { release.countDown(); }
  }

  private static class TasksClose implements AutoCloseable {
    final ManagedSubagentTasks tasks;
    TasksClose(ManagedSubagentTasks tasks) { this.tasks=tasks; }
    public void close() { tasks.close(); }
  }
}
