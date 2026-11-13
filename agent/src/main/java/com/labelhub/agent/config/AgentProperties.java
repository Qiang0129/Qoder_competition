package com.labelhub.agent.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "labelhub")
public class AgentProperties {

  private final Backend backend = new Backend();
  private final Worker worker = new Worker();
  private final Llm llm = new Llm();
  private final Preview preview = new Preview();

  public Backend getBackend() {
    return backend;
  }

  public Worker getWorker() {
    return worker;
  }

  public Llm getLlm() {
    return llm;
  }

  public Preview getPreview() {
    return preview;
  }

  public static class Backend {
    private String baseUrl = "http://localhost:8080";
    private String username = "system_agent";
    private String password = "agent123";
    private String role = "system_agent";
    private String serviceLoginToken = "labelhub-local-service-login-token";

    public String getBaseUrl() {
      return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
      this.baseUrl = trimTrailingSlash(baseUrl);
    }

    public String getUsername() {
      return username;
    }

    public void setUsername(String username) {
      this.username = username;
    }

    public String getPassword() {
      return password;
    }

    public void setPassword(String password) {
      this.password = password;
    }

    public String getRole() {
      return role;
    }

    public void setRole(String role) {
      this.role = role;
    }

    public String getServiceLoginToken() {
      return serviceLoginToken;
    }

    public void setServiceLoginToken(String serviceLoginToken) {
      this.serviceLoginToken = serviceLoginToken;
    }
  }

  public static class Worker {
    private boolean enabled = true;
    private int concurrency = 3;
    private long pollIntervalMs = 5000;
    private long idleDelayMs = 1500;
    private long heartbeatIntervalMs = 30000;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getConcurrency() {
      return concurrency;
    }

    public void setConcurrency(int concurrency) {
      this.concurrency = concurrency;
    }

    public long getPollIntervalMs() {
      return pollIntervalMs;
    }

    public void setPollIntervalMs(long pollIntervalMs) {
      this.pollIntervalMs = pollIntervalMs;
    }

    public long getIdleDelayMs() {
      return idleDelayMs;
    }

    public void setIdleDelayMs(long idleDelayMs) {
      this.idleDelayMs = idleDelayMs;
    }

    public long getHeartbeatIntervalMs() {
      return heartbeatIntervalMs;
    }

    public void setHeartbeatIntervalMs(long heartbeatIntervalMs) {
      this.heartbeatIntervalMs = heartbeatIntervalMs;
    }
  }

  public static class Llm {
    private String baseUrl = "https://www.pqapi.store/v1";
    private String apiKey = "";
    private String model = "gpt-5.5";
    private String reasoningEffort = "high";
    private String wireApi = "responses";
    private long timeoutMs = 120000;
    private final Prompt prompt = new Prompt();

    public Prompt getPrompt() {
      return prompt;
    }

    public String getBaseUrl() {
      return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
      this.baseUrl = trimTrailingSlash(baseUrl);
    }

    public String getApiKey() {
      return apiKey;
    }

    public void setApiKey(String apiKey) {
      this.apiKey = apiKey;
    }

    public String getModel() {
      return model;
    }

    public void setModel(String model) {
      this.model = model;
    }

    public String getReasoningEffort() {
      return reasoningEffort;
    }

    public void setReasoningEffort(String reasoningEffort) {
      this.reasoningEffort = reasoningEffort;
    }

    public String getWireApi() {
      return wireApi;
    }

    public void setWireApi(String wireApi) {
      this.wireApi = wireApi;
    }

    public long getTimeoutMs() {
      return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
      this.timeoutMs = timeoutMs;
    }
  }

  /**
   * Prompt 体量上限，单位为字符数而非 token 数（不引入 tokenizer，属近似控制）。
   * 任一字段或整体超限即 fail-fast，不做截断，避免模型基于不完整数据打分。
   */
  public static class Prompt {
    private int maxRawPayloadChars = 60000;
    private int maxAnswerChars = 40000;
    private int maxSchemaChars = 20000;
    private int maxRuleChars = 20000;
    private int maxTotalChars = 120000;

    public int getMaxRawPayloadChars() {
      return maxRawPayloadChars;
    }

    public void setMaxRawPayloadChars(int maxRawPayloadChars) {
      this.maxRawPayloadChars = maxRawPayloadChars;
    }

    public int getMaxAnswerChars() {
      return maxAnswerChars;
    }

    public void setMaxAnswerChars(int maxAnswerChars) {
      this.maxAnswerChars = maxAnswerChars;
    }

    public int getMaxSchemaChars() {
      return maxSchemaChars;
    }

    public void setMaxSchemaChars(int maxSchemaChars) {
      this.maxSchemaChars = maxSchemaChars;
    }

    public int getMaxRuleChars() {
      return maxRuleChars;
    }

    public void setMaxRuleChars(int maxRuleChars) {
      this.maxRuleChars = maxRuleChars;
    }

    public int getMaxTotalChars() {
      return maxTotalChars;
    }

    public void setMaxTotalChars(int maxTotalChars) {
      this.maxTotalChars = maxTotalChars;
    }
  }

  public static class Preview {
    private String internalToken = "labelhub-local-preview-token";

    public String getInternalToken() {
      return internalToken;
    }

    public void setInternalToken(String internalToken) {
      this.internalToken = internalToken;
    }
  }

  private static String trimTrailingSlash(String value) {
    if (value == null || value.isBlank()) {
      return "";
    }
    return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
  }
}
