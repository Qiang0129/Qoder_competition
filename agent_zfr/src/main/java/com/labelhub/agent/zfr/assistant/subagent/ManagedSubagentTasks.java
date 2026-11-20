package com.labelhub.agent.zfr.assistant.subagent;

import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.permission.AssistantToolScope;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.runtime.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.session.*;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Service;
import java.util.*;
import java.util.concurrent.*;

/** 主会话所属的受管理只读任务；显式续问才启动新 activation，恢复不会自动重跑。 */
@Service
public class ManagedSubagentTasks {
  private final AssistantSubagentService runner;
  private final AgentZfrProperties properties;
  private final ConcurrentMap<String, Task> tasks = new ConcurrentHashMap<>();
  private final ExecutorService workers = Executors.newFixedThreadPool(8, r -> {
    Thread t = new Thread(r, "managed-review"); t.setDaemon(true); return t;
  });
  private final ScheduledThreadPoolExecutor timers = new ScheduledThreadPoolExecutor(1, r -> {
    Thread t = new Thread(r, "managed-review-deadline"); t.setDaemon(true); return t;
  });
  public ManagedSubagentTasks(AssistantSubagentService runner, AgentZfrProperties properties) {
    this.runner = runner; this.properties = properties; timers.setRemoveOnCancelPolicy(true);
  }
  public record View(String taskId, String sessionId, String profile, String status,
      int activation, String result, int seedThroughSeq) {}

  public synchronized View spawn(SessionLog parent, String owner, AssignmentSnapshot snapshot,
      AssistantToolScope scope, SubagentProfile profile, String note, CompletedTurnSeed seed,
      SubagentBudget budget, CancellationToken cancellation, ToolPosition position) {
    restore(parent, owner, snapshot, scope);
    if (tasks.values().stream().filter(t -> t.parent.equals(parent.sessionId())).count() >= 32)
      throw new IllegalStateException("当前会话子任务已达到 32 个上限");
    // 仅清理终结句柄；日志仍保留，未来可从父会话的任务事件恢复。
    if (tasks.size() >= 1000) tasks.entrySet().removeIf(e -> !e.getValue().running() && e.getValue().updated < System.currentTimeMillis() - 3600000L);
    if (tasks.size() >= 1000) throw new IllegalStateException("子任务句柄已满，请稍后重试");
    String id = UUID.randomUUID().toString();
    Task task = new Task(id, parent.sessionId(), owner, snapshot, scope, profile,
        new ManagedSubagentRun("managed-" + id, seed));
    launch(task, parent, snapshot, scope, note, budget, cancellation, position);
    tasks.put(id, task);
    return view(task);
  }
  public synchronized List<View> list(SessionLog parent, String owner, AssignmentSnapshot snapshot,
      AssistantToolScope scope, ToolPosition position) {
    restore(parent, owner, snapshot, scope);
    List<View> result = new ArrayList<>();
    for (Task task : tasks.values()) if (task.parent.equals(parent.sessionId()) && task.owner.equals(owner)
        && Objects.equals(task.assignmentId, snapshot.assignmentId()) && Objects.equals(task.itemId, snapshot.itemId())) {
      report(parent, task, position); result.add(view(task));
    }
    result.sort(Comparator.comparing(View::taskId));
    return List.copyOf(result);
  }
  public View waitFor(SessionLog parent, String owner, AssignmentSnapshot snapshot,
      AssistantToolScope scope, String id, long timeoutMs, CancellationToken cancellation, ToolPosition position) {
    Task task;
    CompletableFuture<SubagentResult> future;
    synchronized (this) {
      restore(parent, owner, snapshot, scope);
      task = owned(parent, owner, snapshot, id); future = task.future;
    }
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.min(30000, Math.max(0, timeoutMs)));
    while (future != null && !future.isDone() && !cancellation.isCancelled() && System.nanoTime() < deadline) {
      try { future.get(Math.min(100, Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()))), TimeUnit.MILLISECONDS); }
      catch (TimeoutException wait) { /* 在短等待边界检查父取消，不中止后台任务。 */ }
      catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); break; }
      catch (ExecutionException failed) { break; }
    }
    synchronized (this) { report(parent, task, position); return view(task); }
  }
  public synchronized View send(SessionLog parent, String owner, AssignmentSnapshot snapshot,
      AssistantToolScope scope, String id, String note, SubagentBudget budget,
      CancellationToken cancellation, ToolPosition position) {
    restore(parent, owner, snapshot, scope);
    Task task = owned(parent, owner, snapshot, id);
    if (task.running()) {
      ReactLoopAgent agent = task.run.agent;
      if (agent == null || !agent.acceptsSteering()) throw new IllegalStateException("子任务正在启动或收尾，请查询状态后重试");
      agent.steer(new Message.User("child-steer-" + UUID.randomUUID(), List.of(new TextBlock(note)), new MessageSource.User()));
    } else {
      report(parent, task, position);
      launch(task, parent, snapshot, scope, note, budget, cancellation, position);
    }
    return view(task);
  }
  public synchronized View cancel(SessionLog parent, String owner, AssignmentSnapshot snapshot,
      AssistantToolScope scope, String id, ToolPosition position) {
    restore(parent, owner, snapshot, scope);
    Task task = owned(parent, owner, snapshot, id);
    if (task.running()) { task.source.cancel(); task.status = "cancelling"; save(parent, task); }
    report(parent, task, position);
    return view(task);
  }
  private void launch(Task task, SessionLog parent, AssignmentSnapshot snapshot, AssistantToolScope scope,
      String note, SubagentBudget budget, CancellationToken cancellation, ToolPosition position) {
    long active = tasks.values().stream().filter(t -> t.parent.equals(parent.sessionId()) && t.running()).count();
    if (active >= properties.getZfr().getSubagents().getMaxConcurrent()) throw new IllegalStateException("子任务并发已满，请先等待已有任务");
    int usageFrom = task.run.session == null ? runner.storedSize(task.run.sessionId) : task.run.session.size();
    if (usageFrom == 0 && task.activation > 0 && task.run.seed != null && task.run.seed.text().isBlank())
      throw new IllegalStateException("Fork 子会话尚未保存资料，请重新 fork_agent，不自动重放父历史");
    SubagentBudget.Permit permit = budget.tryAcquire(cancellation);
    if (permit == null) throw new IllegalStateException("本轮子任务预算或并发已用完");
    int oldUsageFrom = task.run.usageFrom;
    int oldActivation = task.activation;
    String oldStatus = task.status;
    SubagentResult oldResult = task.result;
    boolean oldReported = task.reported;
    task.run.usageFrom = usageFrom;
    task.activation++; task.status = "running"; task.result = null; task.reported = false;
    CancellationSource source = new CancellationSource();
    task.source = source;
    var timedOut = new java.util.concurrent.atomic.AtomicBoolean();
    CancellationToken.Registration link = cancellation.onCancel(source::cancel);
    ScheduledFuture<?> timeout = null;
    try {
      save(parent, task);
      timeout = timers.schedule(() -> {
        if (!source.token().isCancelled()) { timedOut.set(true); source.cancel(); }
      }, budget.timeoutMs(), TimeUnit.MILLISECONDS);
      ScheduledFuture<?> deadline = timeout;
      // 新 activation 只取原作用域与当前作用域交集，续问不能扩大权限。
      AssistantToolScope narrowed = scope.narrowed("subagent:" + task.profile.id(), childTools(task.scope, task.profile));
      task.future = CompletableFuture.supplyAsync(() -> {
        try {
          return runner.runManaged(task.profile, snapshot, task.owner, narrowed, permit, source.token(), note, task.run);
        } finally { permit.close(); deadline.cancel(false); link.close(); }
      }, workers).handle((result, failure) -> {
        synchronized (ManagedSubagentTasks.this) {
          task.result = result;
          task.status = failure != null ? "error" : timedOut.get() ? "timeout"
              : source.token().isCancelled() ? "cancelled" : "completed";
          task.updated = System.currentTimeMillis();
        }
        return result;
      });
    } catch (RuntimeException | Error failed) {
      if (timeout != null) timeout.cancel(false);
      source.cancel(); link.close(); permit.close();
      task.run.usageFrom = oldUsageFrom;
      task.activation = oldActivation; task.status = oldStatus; task.result = oldResult; task.reported = oldReported;
      // 若启动记录已写入而投递失败，追加旧状态；下次恢复不会误判为仍在执行。
      try { save(parent, task); } catch (RuntimeException persist) { failed.addSuppressed(persist); }
      throw failed;
    }
  }

  private static java.util.Set<String> childTools(AssistantToolScope scope, SubagentProfile profile) {
    var allowed = new java.util.ArrayList<>(profile.tools());
    allowed.add(com.labelhub.agent.zfr.assistant.tool.SubmitFindingsTool.NAME);
    return scope.narrowed("child", allowed).allowedTools();
  }
  private Task owned(SessionLog parent, String owner, AssignmentSnapshot snapshot, String id) {
    Task task = tasks.get(id);
    if (task == null || !task.parent.equals(parent.sessionId()) || !task.owner.equals(owner)
        || !Objects.equals(task.assignmentId, snapshot.assignmentId()) || !Objects.equals(task.itemId, snapshot.itemId()))
      throw new IllegalArgumentException("子任务不存在或不属于当前会话与作业");
    return task;
  }
  private void report(SessionLog parent, Task task, ToolPosition position) {
    if (task.running() || task.reported) return;
    if (task.result != null && task.result.usage().tracked()) {
      parent.appendBatch(List.of(new SessionEventData.SubagentUsage(position.turn(), position.step(),
          task.profile.id(), task.run.sessionId, task.status, task.result.usage()), state(task, true)));
    } else parent.append(state(task, true));
    task.reported = true;
  }
  /** 只由主 Loop 调用，后台线程不向正在执行的会话追加消息。 */
  public synchronized List<SessionEventData.SubagentNotice> drainNotices(SessionLog parent, String owner,
      AssignmentSnapshot snapshot, AssistantToolScope scope, ToolPosition position) {
    restore(parent, owner, snapshot, scope);
    Set<String> delivered = new HashSet<>();
    for (var event : parent.events()) if (event.data() instanceof SessionEventData.SubagentNotice n)
      delivered.add(n.taskId() + ":" + n.activation());
    List<SessionEventData.SubagentNotice> notices = new ArrayList<>();
    for (Task task : tasks.values()) {
      if (!task.parent.equals(parent.sessionId()) || !task.owner.equals(owner)
          || !Objects.equals(task.assignmentId, snapshot.assignmentId()) || !Objects.equals(task.itemId, snapshot.itemId())
          || task.activation < 1 || task.running() || delivered.contains(task.id + ":" + task.activation)) continue;
      report(parent, task, position);
      String text = task.result == null ? "子任务结束，未获得有效复核结论；请查询状态后重试。" : task.result.render();
      if (text.length() > 6000) text = text.substring(0, 6000) + "\n[通知已缩略，可通过 subagent 查询完整结果]";
      var notice = new SessionEventData.SubagentNotice(position.turn(), position.step(), task.id, task.activation,
          task.profile.id(), task.status, text);
      parent.append(notice); notices.add(notice);
    }
    notices.sort(Comparator.comparing(SessionEventData.SubagentNotice::taskId));
    return List.copyOf(notices);
  }
  /** 有限等待第一个任务完成；不持有管理锁等待工作线程。 */
  public boolean awaitNotice(SessionLog parent, String owner, AssignmentSnapshot snapshot, CancellationToken token, long maxWaitMs) {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(Math.max(0, maxWaitMs));
    boolean waited = false;
    while (System.nanoTime() < deadline) {
      token.throwIfCancelled();
      synchronized (this) {
        Set<String> delivered = new HashSet<>();
        for (var event : parent.events()) if (event.data() instanceof SessionEventData.SubagentNotice n)
          delivered.add(n.taskId() + ":" + n.activation());
        var own = tasks.values().stream().filter(t -> t.parent.equals(parent.sessionId()) && t.owner.equals(owner)
            && Objects.equals(t.assignmentId, snapshot.assignmentId()) && Objects.equals(t.itemId, snapshot.itemId())
            && t.activation > 0 && !delivered.contains(t.id + ":" + t.activation)).toList();
        if (own.isEmpty() || own.stream().anyMatch(t -> !t.running())) return waited;
      }
      waited = true;
      try { Thread.sleep(50); }
      catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new CancellationException("notification wait interrupted"); }
    }
    return waited;
  }

  private void save(SessionLog parent, Task task) { parent.append(state(task, task.reported)); }
  private SessionEventData.SubagentTask state(Task task, boolean reported) {
    return new SessionEventData.SubagentTask(task.id, task.run.sessionId, task.profile.id(), task.status,
        task.activation, task.assignmentId, task.itemId, reported,
        task.run.seed == null ? -1 : task.run.seed.throughSeq(), task.run.usageFrom);
  }
  private void restore(SessionLog parent, String owner, AssignmentSnapshot snapshot, AssistantToolScope scope) {
    for (SessionEvent event : parent.events()) if (event.data() instanceof SessionEventData.SubagentTask saved && !tasks.containsKey(saved.taskId())) {
      // 同一 task 后面的事件会在下面覆盖，运行中的内存句柄绝不能由旧事件替换。
      SessionEventData.SubagentTask last = saved;
      for (SessionEvent later : parent.events()) if (later.data() instanceof SessionEventData.SubagentTask s && s.taskId().equals(saved.taskId())) last = s;
      var profile = SubagentProfile.byId(last.profileId()).orElse(null);
      if (profile == null) continue;
      Task task = new Task(last.taskId(), parent.sessionId(), owner, snapshot, scope, profile, new ManagedSubagentRun(last.childSessionId(), last.seedThroughSeq() < 0 ? null : new CompletedTurnSeed(last.seedThroughSeq(), "")));
      task.assignmentId = last.assignmentId(); task.itemId = last.itemId(); task.activation = last.activation();
      task.status = List.of("running", "cancelling").contains(last.status()) ? "interrupted" : last.status();
      task.run.usageFrom = last.usageFrom();
      try {
        task.result = runner.restoreResult(last.childSessionId(), profile, last.usageFrom());
        if (task.result != null && !"active".equals(task.result.status())) task.status = "completed";
      } catch (RuntimeException failure) {
        System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING, "Child result unavailable during recovery");
      }
      task.reported = last.reported(); tasks.put(task.id, task);
    }
  }
  private View view(Task task) {
    return new View(task.id, task.run.sessionId, task.profile.id(), task.status, task.activation,
        task.result == null ? ("interrupted".equals(task.status) ? "进程重启后任务未自动执行；可显式续问继续原子会话" : "") : task.result.render(),
        task.run.seed == null ? -1 : task.run.seed.throughSeq());
  }
  @PreDestroy public synchronized void close() {
    tasks.values().forEach(t -> { if (t.source != null) t.source.cancel(); }); workers.shutdown(); timers.shutdown();
  }
  public record ToolPosition(long turn, long step) {}
  private static final class Task {
    final String id, parent, owner;
    String assignmentId, itemId;
    final AssistantToolScope scope;
    final SubagentProfile profile;
    final ManagedSubagentRun run;
    volatile String status = "created";
    int activation;
    boolean reported;
    long updated = System.currentTimeMillis();
    CancellationSource source;
    CompletableFuture<SubagentResult> future;
    SubagentResult result;
    Task(String id, String parent, String owner, AssignmentSnapshot snapshot, AssistantToolScope scope, SubagentProfile profile, ManagedSubagentRun run) {
      this.id=id; this.parent=parent; this.owner=owner; this.scope=scope; this.profile=profile; this.run=run;
      assignmentId=snapshot.assignmentId(); itemId=snapshot.itemId();
    }
    boolean running() { return future != null && !future.isDone(); }
  }
}
