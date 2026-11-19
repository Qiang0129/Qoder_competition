package com.labelhub.agent.zfr.runtime.telemetry;

import com.labelhub.agent.zfr.runtime.llm.TokenUsage;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 观察失败不得改变对话、持久化或取消的结果。
 *
 * SDK、导出器与自定义实现抛出的普通异常都在这里隔离：调用方看到的是
 * 一个永远安全、但可能什么都不记录的操作句柄。
 */
public final class SafeRuntimeTelemetry implements IRuntimeTelemetry {

  private final IRuntimeTelemetry delegate;

  public SafeRuntimeTelemetry(IRuntimeTelemetry delegate) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
  }

  public static IRuntimeTelemetry wrap(IRuntimeTelemetry telemetry) {
    if (telemetry == null || telemetry == NOOP || telemetry instanceof SafeRuntimeTelemetry) {
      return telemetry == null ? NOOP : telemetry;
    }

    return new SafeRuntimeTelemetry(telemetry);
  }

  @Override
  public Operation start(Kind kind, Operation parent, Map<String, Object> attributes) {
    try {
      Operation actualParent = parent instanceof SafeOperation safe ? safe.delegate : parent;
      return new SafeOperation(Objects.requireNonNull(
          delegate.start(kind, actualParent, attributes), "telemetry operation"));
    } catch (RuntimeException ignored) {
      return NONE;
    }
  }

  private static final class SafeOperation implements Operation {

    private final Operation delegate;

    private final AtomicBoolean ended = new AtomicBoolean();

    private SafeOperation(Operation delegate) {
      this.delegate = delegate;
    }

    @Override
    public String traceId() {
      try {
        return delegate.traceId();
      } catch (RuntimeException ignored) {
        return "";
      }
    }

    @Override
    public void attribute(String name, Object value) {
      try {
        delegate.attribute(name, value);
      } catch (RuntimeException ignored) {
        // 观察是旁路能力，任何失败都不影响主流程。
      }
    }

    @Override
    public void firstOutput() {
      try {
        delegate.firstOutput();
      } catch (RuntimeException ignored) {
        // 同上。
      }
    }

    @Override
    public void usage(TokenUsage usage) {
      try {
        delegate.usage(usage);
      } catch (RuntimeException ignored) {
        // 同上。
      }
    }

    @Override
    public void finish(String outcome, String errorType) {
      if (ended.compareAndSet(false, true)) {
        try {
          delegate.finish(outcome, errorType);
        } catch (RuntimeException ignored) {
          // 同上。
        }
      }
    }
  }
}
