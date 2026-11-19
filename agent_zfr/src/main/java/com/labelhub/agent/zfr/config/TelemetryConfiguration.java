package com.labelhub.agent.zfr.config;

import com.labelhub.agent.zfr.infrastructure.telemetry.OtelRuntimeTelemetry;
import com.labelhub.agent.zfr.infrastructure.telemetry.OtelSettings;
import com.labelhub.agent.zfr.runtime.telemetry.IRuntimeTelemetry;
import com.labelhub.agent.zfr.runtime.telemetry.SafeRuntimeTelemetry;
import java.time.Duration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 运行观察的装配。
 *
 * 默认关闭：不创建 SDK、不启动导出线程、不发起网络请求。
 * 打开后由本配置持有 SDK 生命周期，退出时先排空队列再关闭；
 * 端点写错等装配失败只降级为无操作实现，不让服务起不来。
 */
@Configuration(proxyBeanMethods = false)
public class TelemetryConfiguration {

  private static final System.Logger LOG =
      System.getLogger(TelemetryConfiguration.class.getName());

  @Bean
  @ConditionalOnProperty(
      prefix = "labelhub.zfr.telemetry",
      name = "enabled",
      havingValue = "true")
  public IRuntimeTelemetry otelRuntimeTelemetry(AgentZfrProperties properties) {
    AgentZfrProperties.Telemetry telemetry = properties.getZfr().getTelemetry();

    try {
      OtelSettings settings = OtelSettings.fromBase(
          telemetry.getServiceName(),
          telemetry.getEndpoint(),
          telemetry.getTracesEndpoint(),
          telemetry.getMetricsEndpoint(),
          telemetry.getSampleRatio(),
          Duration.ofMillis(Math.max(1000L, telemetry.getMetricIntervalMs())));

      return SafeRuntimeTelemetry.wrap(OtelRuntimeTelemetry.create(settings));
    } catch (RuntimeException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "OTel telemetry disabled after setup failure: " + failure.getMessage());
      return IRuntimeTelemetry.NOOP;
    }
  }

  @Bean
  @ConditionalOnProperty(
      prefix = "labelhub.zfr.telemetry",
      name = "enabled",
      havingValue = "false",
      matchIfMissing = true)
  public IRuntimeTelemetry noopRuntimeTelemetry() {
    return IRuntimeTelemetry.NOOP;
  }
}
