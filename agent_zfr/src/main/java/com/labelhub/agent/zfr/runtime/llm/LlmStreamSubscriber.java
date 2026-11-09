package com.labelhub.agent.zfr.runtime.llm;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.function.Consumer;

/**
 * 收集一次模型调用的流式结果。
 * 每次调用创建一个实例。
 */
public final class LlmStreamSubscriber implements Flow.Subscriber<StreamChunk> {

  private static final System.Logger LOG =
      System.getLogger(LlmStreamSubscriber.class.getName());

  private final BlockAssembler assembler = new BlockAssembler();

  private final CompletableFuture<LlmCallResult> completion = new CompletableFuture<>();

  private Flow.Subscription subscription;

  private CancellationToken.Registration cancellationRegistration;

  /** 是否已经取得本次调用的终结处理权。 */
  private boolean settled;

  private final Consumer<StreamChunk> observer;

  public LlmStreamSubscriber(CancellationToken cancellation) {
    this(cancellation, chunk -> {});
  }

  /** 在分片通过组装校验后通知实时视图；观察者不得抛出异常。 */
  public LlmStreamSubscriber(CancellationToken cancellation, Consumer<StreamChunk> observer) {
    Objects.requireNonNull(cancellation, "cancellation");
    this.observer = Objects.requireNonNull(observer, "observer");

    CancellationToken.Registration registered =
        cancellation.onCancel(() -> terminate(true, null));

    boolean closeImmediately;

    synchronized (this) {
      closeImmediately = settled;

      if (!closeImmediately) {
        cancellationRegistration = registered;
      }
    }

    // 注册时可能已经取消，回调已经先执行了。
    if (closeImmediately) {
      closeRegistration(registered);
    }
  }

  /** 开始订阅，并处理订阅过程中的同步异常。 */
  public void subscribeTo(Flow.Publisher<StreamChunk> publisher) {
    Objects.requireNonNull(publisher, "publisher");

    synchronized (this) {
      if (settled) {
        return;
      }
    }

    try {
      publisher.subscribe(this);
    } catch (RuntimeException failure) {
      onError(failure);
    }
  }

  /** 返回只读的异步结果视图。 */
  public CompletionStage<LlmCallResult> result() {
    return completion.minimalCompletionStage();
  }

  @Override
  public void onSubscribe(Flow.Subscription incoming) {
    Objects.requireNonNull(incoming, "incoming");

    boolean reject;

    synchronized (this) {
      reject = settled || subscription != null;

      if (!reject) {
        subscription = incoming;
      }
    }

    if (reject) {
      cancelSubscription(incoming);
      return;
    }

    try {
      // 当前直接接收本次生成的全部分片。
      incoming.request(Long.MAX_VALUE);
    } catch (RuntimeException failure) {
      onError(failure);
    }
  }

  @Override
  public void onNext(StreamChunk chunk) {
    RuntimeException failure = null;

    synchronized (this) {
      if (settled) {
        return;
      }

      try {
        assembler.push(chunk);
        observer.accept(chunk);
      } catch (RuntimeException error) {
        failure = error;
      }
    }

    if (failure != null) {
      onError(failure);
    }
  }

  @Override
  public void onError(Throwable failure) {
    Objects.requireNonNull(failure, "failure");
    terminate(false, failure);
  }

  @Override
  public void onComplete() {
    terminate(false, null);
  }

  /**
   * 正常结束、异常和取消都经过这里。
   * 只有第一次进入的终结操作会生效。
   */
  private void terminate(boolean cancelled, Throwable failure) {
    Flow.Subscription currentSubscription;
    CancellationToken.Registration currentRegistration;

    LlmCallResult outcome = null;
    Throwable terminalFailure = failure;

    synchronized (this) {
      if (settled) {
        return;
      }

      settled = true;

      currentSubscription = subscription;
      subscription = null;

      currentRegistration = cancellationRegistration;
      cancellationRegistration = null;

      if (terminalFailure == null) {
        try {
          FinishReason reason;

          if (cancelled) {
            reason = new FinishReason.Aborted(
                new LlmFailure("CANCELLED", "Model call was cancelled")
            );
          } else {
            // 没收到 Finish 就结束，视为协议异常。
            reason = assembler.finish();
          }

          List<ContentBlock> content;

          if (reason instanceof FinishReason.Aborted
              || reason instanceof FinishReason.Error) {
            content = assembler.interruptedBlocks();
          } else {
            content = assembler.blocks();
          }

          outcome = new LlmCallResult(content, assembler.usage(), reason);
        } catch (RuntimeException error) {
          terminalFailure = error;
        }
      }
    }

    // 取消订阅可能同步触发其他回调，所以清理和完成通知都放在锁外。
    if (cancelled || terminalFailure != null) {
      cancelSubscription(currentSubscription);
    }

    closeRegistration(currentRegistration);

    if (terminalFailure != null) {
      completion.completeExceptionally(terminalFailure);
    } else {
      completion.complete(outcome);
    }
  }

  private static void cancelSubscription(Flow.Subscription subscription) {
    if (subscription == null) {
      return;
    }

    try {
      subscription.cancel();
    } catch (RuntimeException failure) {
      LOG.log(
          System.Logger.Level.WARNING,
          "Failed to cancel model subscription",
          failure
      );
    }
  }

  private static void closeRegistration(CancellationToken.Registration registration) {
    if (registration == null) {
      return;
    }

    try {
      registration.close();
    } catch (RuntimeException failure) {
      LOG.log(
          System.Logger.Level.WARNING,
          "Failed to remove cancellation callback",
          failure
      );
    }
  }
}
