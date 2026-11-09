package com.labelhub.agent.zfr.infrastructure.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.ILlmRuntimePort;
import com.labelhub.agent.zfr.runtime.llm.GenerateOptions;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;

/**
 * Chat Completions 协议的模型运行时。
 *
 * 一个实例绑定一次请求使用的端点与协议开关，不保存会话状态；
 * HttpClient 与线程池由工厂共享，请求结束后不能关闭它们。
 */
public final class ChatCompletionsLlmRuntime implements ILlmRuntimePort {

  private final HttpClient httpClient;
  private final ObjectMapper objectMapper;
  private final ChatCompletionsEndpoint endpoint;
  private final ChatCompletionsRequestEncoder requestEncoder;
  private final ChatCompletionsErrorDecoder errorDecoder;
  private final ChatCompletionsUsageDecoder usageDecoder = new ChatCompletionsUsageDecoder();
  private final ChatCompletionsFinishReasonDecoder finishReasonDecoder =
      new ChatCompletionsFinishReasonDecoder();
  private final ExecutorService ioExecutor;
  private final ScheduledExecutorService scheduler;
  private final Duration requestTimeout;
  private final Duration idleTimeout;

  public ChatCompletionsLlmRuntime(
      HttpClient httpClient,
      ObjectMapper objectMapper,
      ChatCompletionsEndpoint endpoint,
      ChatCompletionsRequestEncoder requestEncoder,
      ExecutorService ioExecutor,
      ScheduledExecutorService scheduler,
      Duration requestTimeout,
      Duration idleTimeout
  ) {
    this.httpClient = Objects.requireNonNull(httpClient, "httpClient");
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.endpoint = Objects.requireNonNull(endpoint, "endpoint");
    this.requestEncoder = Objects.requireNonNull(requestEncoder, "requestEncoder");
    this.errorDecoder = new ChatCompletionsErrorDecoder(objectMapper);
    this.ioExecutor = Objects.requireNonNull(ioExecutor, "ioExecutor");
    this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
    this.requestTimeout = Objects.requireNonNull(requestTimeout, "requestTimeout");
    this.idleTimeout = Objects.requireNonNull(idleTimeout, "idleTimeout");

    if (endpoint.wireApi() != null
        && !ChatCompletionsEndpoint.WIRE_API_CHAT_COMPLETIONS.equals(endpoint.wireApi())) {
      throw new IllegalArgumentException("Unsupported wire api: " + endpoint.wireApi());
    }
  }

  @Override
  public Flow.Publisher<StreamChunk> stream(
      GenerateOptions request,
      CancellationToken cancellation
  ) {
    Objects.requireNonNull(request, "request");
    Objects.requireNonNull(cancellation, "cancellation");

    ObjectNode payload = requestEncoder.encode(request);

    String json;
    try {
      json = objectMapper.writeValueAsString(payload);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("Failed to encode model request", failure);
    }

    HttpRequest.Builder builder = HttpRequest.newBuilder(
            URI.create(endpoint.resolveChatCompletionsUrl())
        )
        .timeout(requestTimeout)
        .header("Content-Type", "application/json")
        .header("Accept", "text/event-stream")
        .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));

    // 兼容不校验密钥的本地网关；有密钥时才发送认证头。
    if (!endpoint.apiKey().isBlank()) {
      builder.header("Authorization", "Bearer " + endpoint.apiKey());
    }

    HttpRequest httpRequest = builder.build();

    return new ChatCompletionsHttpPublisher(
        httpClient,
        httpRequest,
        cancellation,
        () -> new ChatCompletionsStreamDecoder(
            objectMapper, usageDecoder, finishReasonDecoder
        ),
        errorDecoder,
        ioExecutor,
        scheduler,
        idleTimeout
    );
  }
}
