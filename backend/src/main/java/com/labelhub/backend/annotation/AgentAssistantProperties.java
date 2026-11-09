package com.labelhub.backend.annotation;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * AI 标注助手 ReAct 链路（agent_zfr）的接入配置。
 *
 * enabled 为 true 时，标注助手请求会转发到 agent_zfr；
 * 旧实现 LabelerAssistantService 保留，仅在关闭开关或代理失败时回退使用。
 */
@Component
@ConfigurationProperties(prefix = "labelhub.agent-assistant")
public class AgentAssistantProperties {

  /** 是否启用 agent_zfr 的 ReAct 链路。 */
  private boolean enabled = true;

  /** agent_zfr 服务地址。 */
  private String baseUrl = "http://localhost:8092";

  /** 与 agent_zfr 约定的内部调用令牌。 */
  private String internalToken = "";

  /** 连接 agent_zfr 的超时时间。 */
  private int connectTimeoutMs = 5000;

  /** 等待 agent_zfr 响应的整体超时时间。 */
  private int requestTimeoutMs = 180000;

  /** 代理尚未向前端输出任何事件时，是否回退到旧链路。 */
  private boolean fallbackToLegacy = true;

  public boolean isEnabled() {
    return enabled;
  }

  public void setEnabled(boolean enabled) {
    this.enabled = enabled;
  }

  public String getBaseUrl() {
    return baseUrl;
  }

  public void setBaseUrl(String baseUrl) {
    this.baseUrl = baseUrl;
  }

  public String getInternalToken() {
    return internalToken;
  }

  public void setInternalToken(String internalToken) {
    this.internalToken = internalToken;
  }

  public int getConnectTimeoutMs() {
    return connectTimeoutMs;
  }

  public void setConnectTimeoutMs(int connectTimeoutMs) {
    this.connectTimeoutMs = connectTimeoutMs;
  }

  public int getRequestTimeoutMs() {
    return requestTimeoutMs;
  }

  public void setRequestTimeoutMs(int requestTimeoutMs) {
    this.requestTimeoutMs = requestTimeoutMs;
  }

  public boolean isFallbackToLegacy() {
    return fallbackToLegacy;
  }

  public void setFallbackToLegacy(boolean fallbackToLegacy) {
    this.fallbackToLegacy = fallbackToLegacy;
  }
}
