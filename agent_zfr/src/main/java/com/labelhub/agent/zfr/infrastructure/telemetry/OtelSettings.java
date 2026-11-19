package com.labelhub.agent.zfr.infrastructure.telemetry;

import java.time.Duration;

/**
 * OTLP 导出参数。
 *
 * 端点既可以是 Collector 的基础地址（自动追加 /v1/traces、/v1/metrics），
 * 也可以是某个信号的完整地址；两者混用时以显式配置为准。
 */
public record OtelSettings(
    String serviceName,
    String tracesEndpoint,
    String metricsEndpoint,
    double sampleRatio,
    Duration metricInterval
) {

  public OtelSettings {
    serviceName = blankTo(serviceName, "labelhub-agent-zfr");
    tracesEndpoint = requireHttp(tracesEndpoint, "/v1/traces");
    metricsEndpoint = requireHttp(metricsEndpoint, "/v1/metrics");
    sampleRatio = Math.max(0d, Math.min(1d, sampleRatio));
    metricInterval = metricInterval == null || metricInterval.isNegative() || metricInterval.isZero()
        ? Duration.ofSeconds(30)
        : metricInterval;
  }

  /**
   * 由基础地址构造两个信号端点。
   *
   * @param baseEndpoint 例如 http://127.0.0.1:4318
   */
  public static OtelSettings fromBase(
      String serviceName,
      String baseEndpoint,
      double sampleRatio,
      Duration metricInterval
  ) {
    return fromBase(serviceName, baseEndpoint, null, null, sampleRatio, metricInterval);
  }

  /**
   * 允许分别覆盖两个信号的完整地址。
   *
   * 某些部署把 Trace 与 Metric 发往不同 Collector；留空时仍回落到基础地址，
   * 不需要同时维护三个变量。
   */
  public static OtelSettings fromBase(
      String serviceName,
      String baseEndpoint,
      String tracesEndpoint,
      String metricsEndpoint,
      double sampleRatio,
      Duration metricInterval
  ) {
    String base = blankTo(baseEndpoint, "http://127.0.0.1:4318");
    String trimmedBase = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;

    return new OtelSettings(
        serviceName,
        blankTo(tracesEndpoint, trimmedBase + "/v1/traces"),
        blankTo(metricsEndpoint, trimmedBase + "/v1/metrics"),
        sampleRatio,
        metricInterval);
  }

  private static String requireHttp(String value, String path) {
    String endpoint = value == null || value.isBlank() ? "http://127.0.0.1:4318" + path : value.trim();

    if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
      throw new IllegalArgumentException("OTLP endpoint must start with http:// or https://");
    }

    if (endpoint.contains("/v1/traces") || endpoint.contains("/v1/metrics")) {
      return endpoint;
    }

    return endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) + path : endpoint + path;
  }

  private static String blankTo(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value.trim();
  }
}
