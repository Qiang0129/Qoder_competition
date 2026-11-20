package com.labelhub.agent.zfr.assistant.subagent;

import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import java.util.Objects;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一次父轮次内的子 Agent 预算。
 *
 * 与 gode-harness 的 maxConcurrent / maxTasks / timeout 一致，只是粒度更小：
 * 标注助手一轮最多派发一小组复核，避免一次提问扩散成多轮模型调用。
 *
 * 每次派发先占一个「运行名额」，再占一个「并发槽位」；运行结束必须 {@link Permit#close()}，
 * 否则槽位不会释放。工具调用次数由 {@link Permit#tryCall()} 单独计数。
 */
public final class SubagentBudget {

  private final int maxRunsPerTurn;
  private final int maxToolCallsPerRun;
  private final long timeoutMs;
  private final AtomicInteger remainingRuns;
  private final Semaphore concurrency;

  public SubagentBudget(AgentZfrProperties.Subagents config) {
    Objects.requireNonNull(config, "config");

    this.maxRunsPerTurn = Math.max(0, config.getMaxRunsPerTurn());
    this.maxToolCallsPerRun = Math.max(1, config.getMaxToolCallsPerRun());
    this.timeoutMs = Math.max(1000L, config.getTimeoutMs());
    this.remainingRuns = new AtomicInteger(maxRunsPerTurn);
    this.concurrency = new Semaphore(Math.max(1, config.getMaxConcurrent()));
  }

  /** 异步 spawn 不阻塞父 Loop 等槽；先占并发，失败不消耗运行额度。 */
  public Permit tryAcquire(CancellationToken cancellation) {
    cancellation.throwIfCancelled();
    if (!concurrency.tryAcquire()) return null;
    while (true) {
      int left = remainingRuns.get();
      if (left <= 0) { concurrency.release(); return null; }
      if (remainingRuns.compareAndSet(left, left - 1)) return new Permit(new AtomicInteger(maxToolCallsPerRun), maxToolCallsPerRun);
    }
  }

  /**
   * 占用一个运行名额与并发槽位。
   *
   * @return 预算耗尽或等待超时时返回 null，调用方应给出明确的跳过结果
   */
  public Permit acquire(CancellationToken cancellation) {
    cancellation.throwIfCancelled();

    while (true) {
      int left = remainingRuns.get();

      if (left <= 0) {
        return null;
      }
      if (remainingRuns.compareAndSet(left, left - 1)) {
        break;
      }
    }

    try {
      if (!concurrency.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) {
        remainingRuns.incrementAndGet();
        return null;
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      remainingRuns.incrementAndGet();
      return null;
    }

    return new Permit(new AtomicInteger(maxToolCallsPerRun), maxToolCallsPerRun);
  }

  /** 剩余可派发的运行次数，用于工具回报。 */
  public int remainingRuns() {
    return remainingRuns.get();
  }

  public int maxRunsPerTurn() {
    return maxRunsPerTurn;
  }

  public long timeoutMs() {
    return timeoutMs;
  }

  /** 一次子 Agent 运行的占用凭证。 */
  public final class Permit implements AutoCloseable {

    private final AtomicInteger remainingCalls;
    private final int totalCalls;
    private final AtomicBoolean closed = new AtomicBoolean();

    private Permit(AtomicInteger remainingCalls, int totalCalls) {
      this.remainingCalls = remainingCalls;
      this.totalCalls = totalCalls;
    }

    /** 占用一次工具调用；用完返回 false。 */
    public boolean tryCall() {
      while (true) {
        int left = remainingCalls.get();

        if (left <= 0) {
          return false;
        }
        if (remainingCalls.compareAndSet(left, left - 1)) {
          return true;
        }
      }
    }

    /** 已发生的工具调用次数。 */
    public int usedCalls() {
      return totalCalls - Math.max(0, remainingCalls.get());
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        concurrency.release();
      }
    }
  }
}
