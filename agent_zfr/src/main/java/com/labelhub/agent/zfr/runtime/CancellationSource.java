package com.labelhub.agent.zfr.runtime;

import java.util.Objects;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 取消信号的控制方。
 * 每次独立执行创建一个实例。
 */
public final class CancellationSource {

  private static final System.Logger LOG =
      System.getLogger(CancellationSource.class.getName());

  private final AtomicBoolean cancelled = new AtomicBoolean(false);

  private final CopyOnWriteArrayList<CallbackRegistration> callbacks =
      new CopyOnWriteArrayList<>();

  /** 向执行方提供的只读取消接口。 */
  private final CancellationToken token = new CancellationToken() {

    @Override
    public boolean isCancelled() {
      return cancelled.get();
    }

    @Override
    public Registration onCancel(Runnable callback) {
      return register(callback);
    }
  };

  public CancellationToken token() {
    return token;
  }

  /**
   * 发起取消。
   *
   * @return 首次发起取消返回 true，重复取消返回 false
   */
  public boolean cancel() {
    if (!cancelled.compareAndSet(false, true)) {
      return false;
    }

    for (CallbackRegistration registration : callbacks) {
      registration.fire();
    }

    callbacks.clear();

    return true;
  }

  private CancellationToken.Registration register(Runnable callback) {
    Objects.requireNonNull(callback, "callback");

    CallbackRegistration registration = new CallbackRegistration(callback);

    if (cancelled.get()) {
      registration.fire();
      return registration;
    }

    callbacks.add(registration);

    // 防止取消发生在前一次检查与加入列表之间。
    if (cancelled.get()) {
      callbacks.remove(registration);
      registration.fire();
    }

    return registration;
  }

  /** 一次回调注册，执行和解除注册只能有一个先取得执行权。 */
  private final class CallbackRegistration implements CancellationToken.Registration {

    private final Runnable callback;

    private final AtomicBoolean active = new AtomicBoolean(true);

    private CallbackRegistration(Runnable callback) {
      this.callback = callback;
    }

    private void fire() {
      if (!active.compareAndSet(true, false)) {
        return;
      }

      callbacks.remove(this);

      try {
        callback.run();
      } catch (RuntimeException failure) {
        // 单个回调失败，不影响其他回调收到取消通知。
        LOG.log(
            System.Logger.Level.WARNING,
            "Cancellation callback failed",
            failure
        );
      }
    }

    @Override
    public void close() {
      active.set(false);
      callbacks.remove(this);
    }
  }
}
