package com.labelhub.agent.zfr.runtime;

import java.util.concurrent.CancellationException;

/** 一次操作的取消信号。 */
public interface CancellationToken {

  /** 是否已经请求取消。 */
  boolean isCancelled();

  /**
   * 注册取消回调，每次注册最多调用一次。
   * 已取消时，会在当前线程立即调用。
   *
   * @return 用于解除注册的句柄
   */
  Registration onCancel(Runnable callback);

  /** 已取消时抛出异常。 */
  default void throwIfCancelled() {
    if (isCancelled()) {
      throw new CancellationException("Operation was cancelled");
    }
  }

  /** 取消回调的注册句柄。 */
  @FunctionalInterface
  interface Registration extends AutoCloseable {

    @Override
    void close();
  }
}
