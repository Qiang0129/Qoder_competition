package com.labelhub.agent.zfr.infrastructure.telemetry;

import com.labelhub.agent.zfr.runtime.llm.TokenUsage;
import com.labelhub.agent.zfr.runtime.telemetry.IRuntimeTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.metrics.DoubleHistogram;
import io.opentelemetry.api.metrics.LongCounter;
import io.opentelemetry.api.metrics.LongUpDownCounter;
import io.opentelemetry.api.metrics.Meter;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Context;
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * OpenTelemetry Java SDK 适配器。
 *
 * 不安装全局 Provider，也不需要 -javaagent：SDK 实例由本对象持有，
 * 关闭时排空异步队列。父操作显式传递，不依赖跨线程的当前 Span，
 * 并行子 Agent 与多个会话不会串链。
 *
 * 只上报白名单字段：消息正文、思考正文、工具参数与结果、地址与密钥
 * 都不进入 Trace；会话/调用 ID 只做 Span 属性，不作为指标标签。
 */
public final class OtelRuntimeTelemetry implements IRuntimeTelemetry, AutoCloseable {

  /** 允许出现的 Trace 字段；不在列表内的属性直接丢弃。 */
  private static final Set<String> TRACE_FIELDS = Set.of(
      "session.id",
      "agent.id",
      "labelhub.turn",
      "labelhub.step",
      "gen_ai.provider.name",
      "gen_ai.request.model",
      "gen_ai.response.finish_reason",
      "labelhub.model.purpose",
      "labelhub.model.attempt",
      "tool.name",
      "tool.call.id",
      "labelhub.compaction.mode",
      "labelhub.context.tokens_before",
      "labelhub.context.tokens_after",
      "labelhub.tool.result.chars",
      "labelhub.tool.result.truncated"
  );

  /** 只把低基数字段作为指标维度，避免会话 ID 撑爆时间序列。 */
  private static final List<String> DIMENSIONS = List.of(
      "gen_ai.provider.name",
      "gen_ai.request.model",
      "labelhub.model.purpose",
      "tool.name",
      "labelhub.compaction.mode"
  );

  private static final List<Double> BUCKETS = List.of(
      0.005, 0.01, 0.05, 0.1, 0.25, 0.5, 1d, 2.5, 5d, 10d, 30d, 60d, 120d, 300d);

  private final OpenTelemetrySdk sdk;

  private final Tracer tracer;

  private final LongCounter operations;

  private final LongUpDownCounter active;

  private final DoubleHistogram duration;

  private final DoubleHistogram firstOutput;

  private final LongCounter tokens;

  private final LongCounter usageReports;

  private final AtomicBoolean closed = new AtomicBoolean();

  public static OtelRuntimeTelemetry create(OtelSettings settings) {
    Objects.requireNonNull(settings, "settings");

    Resource resource = Resource.create(Attributes.of(
        AttributeKey.stringKey("service.name"), settings.serviceName(),
        AttributeKey.stringKey("service.version"), "0.1.0"));

    OtlpHttpSpanExporter spanExporter = OtlpHttpSpanExporter.builder()
        .setEndpoint(settings.tracesEndpoint())
        .setTimeout(Duration.ofSeconds(3))
        .build();

    SdkTracerProvider traces = SdkTracerProvider.builder()
        .setResource(resource)
        .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(settings.sampleRatio())))
        .addSpanProcessor(BatchSpanProcessor.builder(spanExporter)
            .setMaxQueueSize(2048)
            .setMaxExportBatchSize(256)
            .setScheduleDelay(Duration.ofSeconds(1))
            .setExporterTimeout(Duration.ofSeconds(3))
            .build())
        .build();

    try {
      OtlpHttpMetricExporter metricExporter = OtlpHttpMetricExporter.builder()
          .setEndpoint(settings.metricsEndpoint())
          .setTimeout(Duration.ofSeconds(3))
          .build();

      SdkMeterProvider metrics = SdkMeterProvider.builder()
          .setResource(resource)
          .registerMetricReader(PeriodicMetricReader.builder(metricExporter)
              .setInterval(settings.metricInterval())
              .build())
          .build();

      try {
        return new OtelRuntimeTelemetry(OpenTelemetrySdk.builder()
            .setTracerProvider(traces)
            .setMeterProvider(metrics)
            .build());
      } catch (RuntimeException | Error failure) {
        metrics.close();
        throw failure;
      }
    } catch (RuntimeException | Error failure) {
      traces.close();
      throw failure;
    }
  }

  /** 也允许测试装配内存 Exporter/Reader；SDK 的关闭责任转移给本实例。 */
  public OtelRuntimeTelemetry(OpenTelemetrySdk sdk) {
    this.sdk = Objects.requireNonNull(sdk, "sdk");
    tracer = sdk.getTracer("com.labelhub.agent.zfr.runtime", "0.1.0");

    Meter meter = sdk.getMeter("com.labelhub.agent.zfr.runtime");
    operations = meter.counterBuilder("labelhub.runtime.operations")
        .setDescription("Finished runtime operations").build();
    active = meter.upDownCounterBuilder("labelhub.runtime.active")
        .setDescription("Currently running operations").build();
    duration = meter.histogramBuilder("labelhub.runtime.duration")
        .setUnit("s").setExplicitBucketBoundariesAdvice(BUCKETS).build();
    firstOutput = meter.histogramBuilder("labelhub.model.first_output")
        .setUnit("s").setExplicitBucketBoundariesAdvice(BUCKETS).build();
    tokens = meter.counterBuilder("labelhub.model.tokens").setUnit("{token}").build();
    usageReports = meter.counterBuilder("labelhub.model.usage_reports")
        .setDescription("Calls with or without reported usage").build();
  }

  @Override
  public Operation start(Kind kind, Operation parent, Map<String, Object> attributes) {
    if (closed.get()) {
      return NONE;
    }

    Context parentContext = parent instanceof Observation observation
        ? observation.context
        : Context.root();
    Span span = tracer.spanBuilder(kind.spanName())
        .setParent(parentContext)
        .setSpanKind(kind == Kind.MODEL ? SpanKind.CLIENT : SpanKind.INTERNAL)
        .startSpan();

    Observation observation = new Observation(kind, span, parentContext.with(span));

    if (attributes != null) {
      attributes.forEach(observation::attribute);
    }

    observation.metricDimensions = observation.dimensions();
    active.add(1, observation.metricDimensions);
    return observation;
  }

  private final class Observation implements Operation {

    private final Kind kind;

    private final Span span;

    private final Context context;

    private final long started = System.nanoTime();

    private final AtomicBoolean ended = new AtomicBoolean();

    private final AtomicLong firstOutputNanos = new AtomicLong(-1);

    private final Map<String, String> dimensions = new HashMap<>();

    private volatile TokenUsage usage;

    private volatile Attributes metricDimensions;

    private Observation(Kind kind, Span span, Context context) {
      this.kind = kind;
      this.span = span;
      this.context = context;
    }

    @Override
    public String traceId() {
      return span.getSpanContext().getTraceId();
    }

    @Override
    public synchronized void attribute(String name, Object value) {
      if (ended.get() || name == null || value == null || !TRACE_FIELDS.contains(name)) {
        return;
      }

      if (value instanceof Number number) {
        span.setAttribute(name, number.longValue());
        return;
      }

      String text = clean(value.toString());
      span.setAttribute(name, text);

      if (DIMENSIONS.contains(name)) {
        dimensions.put(name, text);
      }
    }

    private synchronized Attributes dimensions() {
      if (metricDimensions != null) {
        return metricDimensions;
      }

      AttributesBuilder builder = Attributes.builder().put("labelhub.operation", kind.spanName());
      dimensions.forEach(builder::put);
      return builder.build();
    }

    @Override
    public void firstOutput() {
      if (!ended.get()
          && firstOutputNanos.compareAndSet(-1, System.nanoTime() - started)) {
        span.addEvent("model.first_output");
      }
    }

    @Override
    public void usage(TokenUsage usage) {
      if (!ended.get()) {
        this.usage = usage;
      }
    }

    @Override
    public void finish(String outcome, String errorType) {
      if (!ended.compareAndSet(false, true)) {
        return;
      }

      try {
        String status = status(outcome);
        span.setAttribute("labelhub.outcome", status);

        if ("error".equals(status)) {
          span.setStatus(StatusCode.ERROR);
        }
        if (errorType != null && !errorType.isBlank()) {
          span.setAttribute("error.type", safeErrorType(errorType));
        }

        Attributes base = dimensions();
        Attributes result = base.toBuilder().put("labelhub.outcome", status).build();
        operations.add(1, result);
        duration.record((System.nanoTime() - started) / 1_000_000_000d, result);

        if (kind == Kind.MODEL) {
          recordFirstOutput(result);
          recordUsage(base);
        }
      } finally {
        try {
          active.add(-1, dimensions());
        } finally {
          span.end();
        }
      }
    }

    private void recordFirstOutput(Attributes result) {
      long first = firstOutputNanos.get();

      if (first < 0) {
        return;
      }

      double seconds = first / 1_000_000_000d;
      firstOutput.record(seconds, result);
      span.setAttribute("labelhub.model.first_output_seconds", seconds);
    }

    private void recordUsage(Attributes base) {
      TokenUsage value = usage;
      usageReports.add(1, base.toBuilder().put("labelhub.usage.reported", value != null).build());
      span.setAttribute("labelhub.usage.reported", value != null);

      if (value == null) {
        return;
      }

      token(base, "input_uncached", value.inputTokens());
      token(base, "output", value.outputTokens());
      token(base, "cache_read", value.cacheReadTokens());
      token(base, "cache_write", value.cacheWriteTokens());
      token(base, "reasoning", value.reasoningTokens());

      if (value.totalTokens() != null) {
        span.setAttribute("labelhub.usage.total_tokens", value.totalTokens());
      }
    }

    private void token(Attributes base, String type, Long count) {
      if (count == null) {
        return;
      }

      span.setAttribute("labelhub.usage." + type + "_tokens", count);
      tokens.add(count, base.toBuilder().put("labelhub.token.type", type).build());
    }
  }

  private static String status(String outcome) {
    if (outcome == null || outcome.isBlank()) {
      return "error";
    }

    return switch (outcome) {
      case "completed", "success" -> "success";
      case "cancelled", "aborted" -> "cancelled";
      case "skipped", "compacted", "pruned", "max-tokens", "blocked" -> outcome;
      default -> "error";
    };
  }

  private static String clean(String value) {
    String text = value.replaceAll("[\\p{Cntrl}]", " ");
    return text.substring(0, Math.min(text.length(), 128));
  }

  private static String safeErrorType(String value) {
    return value.matches("[A-Za-z0-9_.-]{1,80}") ? value : "OTHER_ERROR";
  }

  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }

    var stopped = sdk.shutdown();
    stopped.join(5, TimeUnit.SECONDS);

    if (!stopped.isSuccess()) {
      System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
          "OTel shutdown did not finish successfully; some monitoring data may be lost");
    }
  }
}
