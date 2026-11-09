package com.labelhub.agent.zfr.infrastructure.llm;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import jakarta.annotation.PreDestroy;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.stereotype.Component;

/**
 * 共享模型调用所需的基础资源，并按端点创建单次使用的运行时。
 *
 * 每轮助手请求的模型配置可能不同（来自 backend 的运行时配置），
 * 因此这里只缓存 HttpClient 和线程池，不缓存模型运行时实例。
 */
@Component
public class ChatCompletionsRuntimeFactory {

  private final ObjectMapper objectMapper;
  private final HttpClient httpClient;
  private final ExecutorService ioExecutor;
  private final ScheduledExecutorService scheduler;
  private final Duration requestTimeout;
  private final Duration idleTimeout;

  public ChatCompletionsRuntimeFactory(
      ObjectMapper objectMapper,
      AgentZfrProperties properties
  ) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");

    long requestTimeoutMs = Math.max(1000L, properties.getZfr().getRequestTimeoutMs());
    long idleTimeoutMs = Math.max(1000L, properties.getZfr().getIdleTimeoutMs());

    this.requestTimeout = Duration.ofMillis(requestTimeoutMs);
    this.idleTimeout = Duration.ofMillis(Math.min(idleTimeoutMs, requestTimeoutMs));

    // 禁止自动重定向，避免把认证头带到其他地址。
    this.httpClient = HttpClient.newBuilder()
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofMillis(Math.min(10_000L, requestTimeoutMs)))
        .build();

    this.ioExecutor = Executors.newCachedThreadPool(daemonThreads("zfr-llm-io-"));
    this.scheduler = Executors.newSingleThreadScheduledExecutor(daemonThreads("zfr-llm-timer-"));
  }

  /**
   * @param maxTokensField 服务端接受的输出上限字段名
   * @param includeUsage   是否要求流式响应附带 usage
   * @param replayReasoning 是否把 reasoning_content 回传给兼容服务
   */
  public ChatCompletionsLlmRuntime create(
      ChatCompletionsEndpoint endpoint,
      String maxTokensField,
      boolean includeUsage,
      boolean replayReasoning
  ) {
    ChatCompletionsMessageEncoder messageEncoder =
        new ChatCompletionsMessageEncoder(objectMapper, replayReasoning);
    ChatCompletionsRequestEncoder requestEncoder = new ChatCompletionsRequestEncoder(
        objectMapper, messageEncoder, maxTokensField, includeUsage
    );

    return new ChatCompletionsLlmRuntime(
        httpClient,
        objectMapper,
        endpoint,
        requestEncoder,
        ioExecutor,
        scheduler,
        requestTimeout,
        idleTimeout
    );
  }

  /**
   * 选择输出上限字段名。
   * 新版 OpenAI 推理模型只接受 max_completion_tokens，其余按通用字段处理。
   */
  public static String defaultMaxTokensField(String model) {
    if (model == null) {
      return "max_tokens";
    }

    String normalized = model.trim().toLowerCase();
    if (normalized.startsWith("gpt-5") || normalized.matches("^o[1-9].*")) {
      return "max_completion_tokens";
    }

    return "max_tokens";
  }

  @PreDestroy
  public void shutdown() {
    ioExecutor.shutdownNow();
    scheduler.shutdownNow();
  }

  private static ThreadFactory daemonThreads(String prefix) {
    AtomicInteger counter = new AtomicInteger();

    return task -> {
      Thread thread = new Thread(task, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }
}
