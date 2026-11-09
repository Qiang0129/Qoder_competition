package com.labelhub.agent.zfr.infrastructure.llm;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.FinishReason;
import com.labelhub.agent.zfr.runtime.llm.LlmFailure;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import java.io.BufferedReader;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 一次模型调用的 HTTP 流式发布者。
 *
 * 单次订阅；订阅者首次 request 后才真正发送 HTTP 请求。
 * 为了让单轮标注助手请求更快结束，这里不实现逐分片的需求等待：
 * 同一工作线程顺序回调 onNext，取消或超时会立即终止读取。
 *
 * HttpClient、线程池和调度器由外部共享管理，单次请求结束不能关闭这些共享资源。
 */
public final class ChatCompletionsHttpPublisher implements Flow.Publisher<StreamChunk> {

  private static final System.Logger LOG =
      System.getLogger(ChatCompletionsHttpPublisher.class.getName());

  /** 限制单行和单个 SSE 事件，避免服务端无界积累一个事件。 */
  private static final int MAX_FRAME_CHARS = 1024 * 1024;

  /** 真正发送请求的 HTTP 客户端，必须禁止自动重定向。 */
  private final HttpClient httpClient;

  /** 已组装好的请求，包含地址、认证头和 JSON 请求体。 */
  private final HttpRequest request;

  /** 外部发来的取消信号。 */
  private final CancellationToken cancellation;

  /** 开始处理响应时，创建本次调用独立的解码器。 */
  private final Supplier<ChatCompletionsStreamDecoder> decoderFactory;

  /** 解析 HTTP 错误正文。 */
  private final ChatCompletionsErrorDecoder errorDecoder;

  /** 执行响应体读取等可能阻塞的工作。 */
  private final ExecutorService ioExecutor;

  /** 调度空闲超时检查，不能和阻塞读取共用同一个工作线程。 */
  private final ScheduledExecutorService scheduler;

  /** 连续多久没有收到服务端数据，视为连接卡住。 */
  private final Duration idleTimeout;

  /** 一个发布者只允许订阅一次，避免重复请求产生重复费用。 */
  private final AtomicBoolean subscribed = new AtomicBoolean();

  public ChatCompletionsHttpPublisher(
      HttpClient httpClient,
      HttpRequest request,
      CancellationToken cancellation,
      Supplier<ChatCompletionsStreamDecoder> decoderFactory,
      ChatCompletionsErrorDecoder errorDecoder,
      ExecutorService ioExecutor,
      ScheduledExecutorService scheduler,
      Duration idleTimeout
  ) {
    this.httpClient = Objects.requireNonNull(httpClient, "httpClient");

    // 不让认证信息随自动重定向发往其他地址。
    if (httpClient.followRedirects() != HttpClient.Redirect.NEVER) {
      throw new IllegalArgumentException("httpClient must not automatically follow redirects");
    }

    this.request = Objects.requireNonNull(request, "request");
    this.cancellation = Objects.requireNonNull(cancellation, "cancellation");
    this.decoderFactory = Objects.requireNonNull(decoderFactory, "decoderFactory");
    this.errorDecoder = Objects.requireNonNull(errorDecoder, "errorDecoder");
    this.ioExecutor = Objects.requireNonNull(ioExecutor, "ioExecutor");
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    Objects.requireNonNull(idleTimeout, "idleTimeout");

    if (idleTimeout.isZero() || idleTimeout.isNegative()) {
      throw new IllegalArgumentException("idleTimeout must be positive");
    }

    try {
      idleTimeout.toNanos();
    } catch (ArithmeticException failure) {
      throw new IllegalArgumentException("idleTimeout is too large", failure);
    }

    this.idleTimeout = idleTimeout;
  }

  @Override
  public void subscribe(Flow.Subscriber<? super StreamChunk> subscriber) {
    Objects.requireNonNull(subscriber, "subscriber");

    if (!subscribed.compareAndSet(false, true)) {
      rejectSubscriber(subscriber);
      return;
    }

    Exchange exchange = new Exchange(subscriber);
    try {
      subscriber.onSubscribe(exchange);
    } catch (RuntimeException | Error failure) {
      exchange.cancel();
    }
  }

  private static void rejectSubscriber(Flow.Subscriber<? super StreamChunk> subscriber) {
    AtomicBoolean cancelled = new AtomicBoolean();
    try {
      subscriber.onSubscribe(new Flow.Subscription() {
        @Override
        public void request(long n) {
          // 不启动第二次 HTTP 请求。
        }

        @Override
        public void cancel() {
          cancelled.set(true);
        }
      });
      if (!cancelled.get()) {
        subscriber.onError(new IllegalStateException("This publisher supports only one subscriber"));
      }
    } catch (RuntimeException | Error ignored) {
      // 不向已经抛出异常的订阅者继续回调。
    }
  }

  /** 一个工作线程处理数据；取消和看门狗只改变状态、解除阻塞。 */
  private final class Exchange implements Flow.Subscription, Runnable {

    private final Flow.Subscriber<? super StreamChunk> subscriber;
    private final Object lock = new Object();
    /** 串行化回调，并使 cancel 返回后不会开始新的回调。 */
    private final Object signalLock = new Object();

    private boolean started;
    private boolean cancelled;
    private boolean done;
    private boolean finishDelivered;
    private boolean resourcesClosed;
    private Throwable protocolFailure;
    private FinishReason stopReason;

    private CancellationToken.Registration registration;
    private CompletableFuture<HttpResponse<InputStream>> responseFuture;
    private InputStream responseBody;
    private ScheduledFuture<?> watchdog;
    private boolean readingNetwork;
    private long readStartedAt;

    private Exchange(Flow.Subscriber<? super StreamChunk> subscriber) {
      this.subscriber = subscriber;
    }

    @Override
    public void request(long n) {
      if (n <= 0) {
        signalError(new IllegalArgumentException("Demand must be positive"));
        return;
      }

      synchronized (lock) {
        if (started || cancelled || done) {
          return;
        }
        started = true;
      }

      start();
    }

    @Override
    public void cancel() {
      synchronized (lock) {
        if (cancelled || done) {
          return;
        }
        cancelled = true;
        lock.notifyAll();
      }
      cleanup();
    }

    private void start() {
      CancellationToken.Registration installed;
      try {
        installed = Objects.requireNonNull(
            cancellation.onCancel(this::abort), "cancellation registration"
        );
      } catch (RuntimeException failure) {
        failProtocol(failure);
        return;
      }

      boolean close;
      synchronized (lock) {
        close = cancelled || resourcesClosed;
        if (!close) {
          registration = installed;
        }
      }
      if (close) {
        closeRegistration(installed);
      }

      // 即使已经取消也要启动工作线程，由它发出唯一的终结分片。
      try {
        ioExecutor.execute(this);
      } catch (RejectedExecutionException failure) {
        cleanup();
        signalError(failure);
      }
    }

    private void abort() {
      stop(new FinishReason.Aborted(new LlmFailure(
          "CANCELLED", "Model call was cancelled"
      )));
    }

    private void stop(FinishReason reason) {
      synchronized (lock) {
        if (cancelled || done || finishDelivered || stopReason != null) {
          return;
        }
        stopReason = reason;
        lock.notifyAll();
      }
      cleanup();
    }

    private void failProtocol(Throwable failure) {
      synchronized (lock) {
        if (cancelled || done || finishDelivered || protocolFailure != null) {
          return;
        }
        protocolFailure = failure;
        lock.notifyAll();
      }
      cleanup();
    }

    @Override
    public void run() {
      Throwable failure = null;
      try {
        checkActive();
        readResponse();
      } catch (Throwable error) {
        failure = unwrap(error);
      } finally {
        cleanup();
      }

      Throwable invalid;
      FinishReason stopped;
      synchronized (lock) {
        if (done) {
          return;
        }
        invalid = protocolFailure;
        stopped = stopReason;
      }

      if (invalid != null) {
        signalError(invalid);
      } else if (stopped != null) {
        finishWith(stopped);
      } else if (failure == null) {
        completeOrError();
      } else if (failure instanceof Error error) {
        // 本地编程错误不能伪装成模型正常完成。
        signalError(error);
      } else if (failure instanceof ProviderFailure provider) {
        finishWith(new FinishReason.Error(provider.failure));
      } else if (failure instanceof HttpTimeoutException) {
        finishWith(error("HTTP_TIMEOUT", "Timed out waiting for the model response"));
      } else if (failure instanceof CharacterCodingException
          || failure instanceof IllegalArgumentException) {
        finishWith(error("MALFORMED_RESPONSE", "Model endpoint returned an invalid stream"));
      } else if (failure instanceof IOException || failure instanceof CancellationException) {
        finishWith(error("CONNECTION_ERROR", "Model connection failed or ended unexpectedly"));
      } else if (failure instanceof InterruptedException) {
        signalError(failure);
        Thread.currentThread().interrupt();
      } else {
        signalError(failure);
      }
    }

    private void readResponse() throws Exception {
      ChatCompletionsStreamDecoder decoder = Objects.requireNonNull(
          decoderFactory.get(), "stream decoder"
      );
      checkActive();

      CompletableFuture<HttpResponse<InputStream>> pending = httpClient.sendAsync(
          request, HttpResponse.BodyHandlers.ofInputStream()
      );
      // 若取消与响应交错，即使 body 尚未绑定到本次状态，也必须关闭它。
      pending.whenComplete((response, failure) -> {
        if (response != null) {
          boolean close;
          synchronized (lock) {
            close = cancelled || resourcesClosed;
          }
          if (close) {
            closeBody(response.body());
          }
        }
      });

      boolean cancelFuture;
      synchronized (lock) {
        cancelFuture = resourcesClosed;
        if (!cancelFuture) {
          responseFuture = pending;
        }
      }
      if (cancelFuture) {
        pending.cancel(true);
        throw new Stopped();
      }

      HttpResponse<InputStream> response = pending.get();
      InputStream body = Objects.requireNonNull(response.body(), "response body");
      boolean close;
      synchronized (lock) {
        close = resourcesClosed;
        if (!close) {
          responseBody = body;
        }
      }
      if (close) {
        closeBody(body);
        throw new Stopped();
      }

      if (response.statusCode() < 200 || response.statusCode() >= 300) {
        throw new ProviderFailure(readHttpFailure(response, body));
      }

      String contentType = response.headers().firstValue("Content-Type").orElse("");
      if (!"text/event-stream".equalsIgnoreCase(contentType.split(";", 2)[0].strip())) {
        throw new ProviderFailure(new LlmFailure(
            "UNSUPPORTED_CONTENT_TYPE", "Model endpoint did not return SSE",
            response.statusCode(), null, requestId(response)
        ));
      }

      String encoding = response.headers().firstValue("Content-Encoding").orElse("identity");
      if (!"identity".equalsIgnoreCase(encoding.strip())) {
        throw new ProviderFailure(new LlmFailure(
            "UNSUPPORTED_CONTENT_ENCODING", "Compressed model streams are not supported"
        ));
      }

      startWatchdog();
      ChatCompletionsSseDecoder frames = new ChatCompletionsSseDecoder();
      SseLines lines = new SseLines(new BufferedReader(new InputStreamReader(
          new ActivityInputStream(body),
          StandardCharsets.UTF_8.newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
      )));

      long frameChars = 0;
      while (true) {
        checkActive();
        String line = lines.readLine();
        if (line == null) {
          frames.endOfInput();
          // 缺少 [DONE] 或缺少结束原因都视为协议异常。
          decoder.endOfInput();
          return;
        }

        if (line.isEmpty()) {
          frameChars = 0;
        } else if (line.equals("data") || line.startsWith("data:")
            || line.startsWith("\uFEFFdata:")) {
          frameChars += line.length() + 1L;
          if (frameChars > MAX_FRAME_CHARS) {
            throw tooLarge();
          }
        }

        Optional<String> data = frames.acceptLine(line);
        if (data.isPresent()) {
          for (StreamChunk chunk : decoder.acceptData(data.get())) {
            emit(chunk);
          }
          if (decoder.hasFinished()) {
            return;
          }
        }
      }
    }

    private void checkActive() {
      synchronized (lock) {
        if (cancelled || protocolFailure != null || stopReason != null) {
          throw new Stopped();
        }
      }
    }

    /**
     * 错误正文按字节上限保护。
     *
     * 正文不写入异常，但会把 error.code/type/message 的受限摘要记入日志，
     * 因为 400/422 多由请求参数兼容性引起，仅靠分类码无法定位。
     */
    private LlmFailure readHttpFailure(
        HttpResponse<InputStream> response,
        InputStream body
    ) throws IOException {
      int status = response.statusCode();
      LlmFailure fallback = errorDecoder.decodeHttpFailure(
          status, null, retryAfter(response), requestId(response)
      );
      String encoding = response.headers().firstValue("Content-Encoding").orElse("identity");
      if (!ChatCompletionsErrorDecoder.canInspectBody(status)) {
        return fallback;
      }

      if (!"identity".equalsIgnoreCase(encoding.strip())) {
        // 压缩正文不展开，但状态码仍要留在日志里，否则只能看到分类码。
        LOG.log(
            System.Logger.Level.WARNING,
            "Model endpoint rejected request: status=" + status
                + " requestId=" + blankIfNull(fallback.requestId())
                + " detail=(compressed body skipped)"
        );
        return fallback;
      }

      // 读取错误正文期间也要防止服务端长时间不响应。
      ScheduledFuture<?> deadline = scheduler.schedule(
          () -> closeBody(body), idleTimeout.toNanos(), TimeUnit.NANOSECONDS
      );

      try {
        byte[] bytes = body.readNBytes(
            ChatCompletionsErrorDecoder.MAX_ERROR_BODY_BYTES + 1
        );

        if (bytes.length <= ChatCompletionsErrorDecoder.MAX_ERROR_BODY_BYTES) {
          LOG.log(
              System.Logger.Level.WARNING,
              "Model endpoint rejected request: status=" + status
                  + " requestId=" + blankIfNull(fallback.requestId())
                  + " size=" + bytes.length
                  + " detail=" + errorDecoder.describeBody(bytes)
          );
        }

        return errorDecoder.decodeHttpFailure(
            status, bytes, fallback.providerRetryAfterMs(), fallback.requestId()
        );
      } catch (IOException readFailure) {
        // 正文读取失败不伪造上下文超限，取消或超时仍优先。
        checkActive();
        return fallback;
      } finally {
        deadline.cancel(false);
      }
    }

    /** 只有本工作线程调用，保证 onNext/onComplete/onError 不并发。 */
    private void emit(StreamChunk chunk) {
      synchronized (signalLock) {
        synchronized (lock) {
          if (done || protocolFailure != null) {
            throw new Stopped();
          }
          if (chunk instanceof StreamChunk.Finish) {
            if (finishDelivered) {
              throw new Stopped();
            }
            finishDelivered = true;
          }
        }
        try {
          subscriber.onNext(chunk);
        } catch (RuntimeException | Error failure) {
          cancel();
          throw new Stopped();
        }
      }
    }

    private void finishWith(FinishReason reason) {
      try {
        emit(new StreamChunk.Finish(reason));
        signalComplete();
      } catch (Stopped ignored) {
        Throwable invalid;
        synchronized (lock) {
          invalid = protocolFailure;
        }
        if (invalid != null) {
          signalError(invalid);
        }
      }
    }

    /** 正常读完响应体时必须已经发出 Finish，否则按协议异常处理。 */
    private void completeOrError() {
      boolean delivered;
      synchronized (lock) {
        delivered = finishDelivered;
      }
      if (!delivered) {
        signalError(new IllegalStateException("Stream completed without Finish"));
        return;
      }
      signalComplete();
    }

    private void signalComplete() {
      synchronized (signalLock) {
        synchronized (lock) {
          if (done || !finishDelivered) {
            return;
          }
          done = true;
        }
        try {
          subscriber.onComplete();
        } catch (RuntimeException | Error ignored) {
          // 资源已经清理，不再向抛出异常的订阅者发送其他信号。
        }
      }
    }

    private void signalError(Throwable failure) {
      synchronized (signalLock) {
        synchronized (lock) {
          if (done || finishDelivered) {
            return;
          }
          done = true;
          cancelled = true;
        }
        try {
          subscriber.onError(failure);
        } catch (RuntimeException | Error ignored) {
          // 不递归调用 onError，也不记录可能含凭据的任意异常内容。
        }
      }
      cleanup();
    }

    private void startWatchdog() {
      long period = Math.max(TimeUnit.MILLISECONDS.toNanos(1),
          Math.min(idleTimeout.toNanos() / 4, TimeUnit.SECONDS.toNanos(1)));
      ScheduledFuture<?> installed = scheduler.scheduleAtFixedRate(
          this::checkIdle, period, period, TimeUnit.NANOSECONDS
      );
      boolean cancel;
      synchronized (lock) {
        cancel = resourcesClosed;
        if (!cancel) {
          watchdog = installed;
        }
      }
      if (cancel) {
        installed.cancel(false);
      }
    }

    private void checkIdle() {
      synchronized (lock) {
        if (!readingNetwork || cancelled || done || finishDelivered) {
          return;
        }
        // 在同一个锁内确定超时，不能把后来开始的新一轮读取误判超时。
        if (System.nanoTime() - readStartedAt < idleTimeout.toNanos()) {
          return;
        }
        if (stopReason == null) {
          stopReason = error("IDLE_TIMEOUT", "Model stream stopped sending data");
          lock.notifyAll();
        }
      }
      // 关闭响应体以解除阻塞读取，由工作线程发出终结分片。
      cleanup();
    }

    private void cleanup() {
      CancellationToken.Registration currentRegistration;
      CompletableFuture<HttpResponse<InputStream>> currentFuture;
      InputStream currentBody;
      ScheduledFuture<?> currentWatchdog;
      synchronized (lock) {
        resourcesClosed = true;
        readingNetwork = false;
        currentRegistration = registration;
        registration = null;
        currentFuture = responseFuture;
        responseFuture = null;
        currentBody = responseBody;
        responseBody = null;
        currentWatchdog = watchdog;
        watchdog = null;
        lock.notifyAll();
      }
      // 关闭流和取消 future 可能触发同步回调，必须放在状态锁外。
      if (currentWatchdog != null) {
        currentWatchdog.cancel(false);
      }
      if (currentFuture != null) {
        currentFuture.cancel(true);
      }
      closeBody(currentBody);
      closeRegistration(currentRegistration);
    }

    /** 按实际字节读取计时，包括心跳和尚未组成完整文本行的字节。 */
    private final class ActivityInputStream extends FilterInputStream {

      private ActivityInputStream(InputStream input) {
        super(input);
      }

      private void beforeRead() {
        synchronized (lock) {
          checkActive();
          readStartedAt = System.nanoTime();
          readingNetwork = true;
        }
      }

      private void afterRead() {
        synchronized (lock) {
          readingNetwork = false;
        }
      }

      @Override
      public int read() throws IOException {
        beforeRead();
        try {
          return in.read();
        } finally {
          afterRead();
        }
      }

      @Override
      public int read(byte[] bytes, int offset, int length) throws IOException {
        beforeRead();
        try {
          return in.read(bytes, offset, length);
        } finally {
          afterRead();
        }
      }
    }
  }

  /** BufferedReader.readLine 本身不限制行长，因此在这里显式分行并限制长度。 */
  private static final class SseLines {

    private final BufferedReader reader;
    private boolean skipLf;

    private SseLines(BufferedReader reader) {
      this.reader = reader;
    }

    private String readLine() throws IOException, ProviderFailure {
      StringBuilder line = new StringBuilder();
      int value;
      while ((value = reader.read()) != -1) {
        if (skipLf) {
          skipLf = false;
          if (value == '\n') {
            continue;
          }
        }
        if (value == '\r') {
          skipLf = true;
          return line.toString();
        }
        if (value == '\n') {
          return line.toString();
        }
        if (line.length() >= MAX_FRAME_CHARS) {
          throw tooLarge();
        }
        line.append((char) value);
      }
      return line.isEmpty() ? null : line.toString();
    }
  }

  private static FinishReason.Error error(String code, String message) {
    return new FinishReason.Error(new LlmFailure(code, message));
  }

  private static Long retryAfter(HttpResponse<?> response) {
    String raw = response.headers().firstValue("Retry-After").orElse(null);
    if (raw == null) {
      return null;
    }
    try {
      long millis = raw.matches("\\d+(?:\\.\\d+)?")
          ? new BigDecimal(raw).multiply(BigDecimal.valueOf(1000))
              .setScale(0, RoundingMode.CEILING).longValueExact()
          : Duration.between(Instant.now(), ZonedDateTime.parse(
              raw, DateTimeFormatter.RFC_1123_DATE_TIME
          ).toInstant()).toMillis();
      return millis > 0 ? millis : null;
    } catch (ArithmeticException | DateTimeParseException ignored) {
      return null;
    }
  }

  private static String blankIfNull(String value) {
    return value == null || value.isBlank() ? "-" : value;
  }

  private static String requestId(HttpResponse<?> response) {
    String id = response.headers().firstValue("x-request-id")
        .or(() -> response.headers().firstValue("request-id"))
        .or(() -> response.headers().firstValue("x-deepseek-request-id"))
        .orElse(null);
    if (id == null || id.isBlank()
        || id.chars().anyMatch(c -> c < 0x20 || c >= 0x7f)) {
      return null;
    }
    return id.substring(0, Math.min(id.length(), 256));
  }

  private static Throwable unwrap(Throwable failure) {
    Throwable current = failure;
    while (current instanceof ExecutionException && current.getCause() != null) {
      current = current.getCause();
    }
    return current;
  }

  private static ProviderFailure tooLarge() {
    return new ProviderFailure(new LlmFailure(
        "RESPONSE_TOO_LARGE", "Model SSE event exceeds the size limit"
    ));
  }

  private static void closeBody(InputStream body) {
    if (body != null) {
      try {
        body.close();
      } catch (IOException | RuntimeException ignored) {
        // 不让清理失败覆盖已经确定的终结结果。
      }
    }
  }

  private static void closeRegistration(CancellationToken.Registration registration) {
    if (registration != null) {
      try {
        registration.close();
      } catch (RuntimeException failure) {
        LOG.log(System.Logger.Level.DEBUG, "Failed to remove cancellation callback", failure);
      }
    }
  }

  private static final class ProviderFailure extends Exception {

    private final LlmFailure failure;

    private ProviderFailure(LlmFailure failure) {
      super(failure.message());
      this.failure = failure;
    }
  }

  private static final class Stopped extends RuntimeException {

    private Stopped() {
      super(null, null, false, false);
    }
  }
}
