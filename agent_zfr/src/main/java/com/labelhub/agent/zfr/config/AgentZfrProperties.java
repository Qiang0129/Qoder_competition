package com.labelhub.agent.zfr.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * ReAct 版标注助手的运行参数。
 *
 * 模型供应商信息默认取自 backend 的模型配置；这里的 llm 段落仅作为 backend 不可用时的兜底。
 */
@ConfigurationProperties(prefix = "labelhub")
public class AgentZfrProperties {

  private Zfr zfr = new Zfr();
  private Backend backend = new Backend();
  private Llm llm = new Llm();

  public Zfr getZfr() {
    return zfr;
  }

  public void setZfr(Zfr zfr) {
    this.zfr = zfr;
  }

  public Backend getBackend() {
    return backend;
  }

  public void setBackend(Backend backend) {
    this.backend = backend;
  }

  public Llm getLlm() {
    return llm;
  }

  public void setLlm(Llm llm) {
    this.llm = llm;
  }

  /** ReAct 循环与上下文预算。 */
  public static class Zfr {

    /** 系统提示词目录。 */
    private String promptsDir = "agent_zfr/prompts";

    /** backend 调用本服务时携带的内部令牌，为空表示不校验（仅本地调试可接受）。 */
    private String internalToken = "";

    /** 单轮请求允许的最大步骤数，包含最后一次直接回答。 */
    private int maxSteps = 6;

    private double temperature = 0.2;

    private int maxOutputTokens = 1200;

    /** 估算上下文窗口大小，用于请求前压缩。 */
    private int contextWindowTokens = 32000;

    /** 单次模型请求的整体超时时间。 */
    private long requestTimeoutMs = 120000;

    /** 模型流连续无数据的最长等待时间，超过后中止本次调用。 */
    private long idleTimeoutMs = 60000;

    /**
     * 输出上限字段名：留空表示按模型名推断，可选 max_tokens / max_completion_tokens。
     *
     * 第三方兼容网关经常只识别 max_tokens，可通过环境变量显式覆盖。
     */
    private String maxTokensField = "";

    /**
     * 是否要求流式响应附带 usage。
     *
     * 部分兼容网关不识别 stream_options 而直接返回 400，因此默认关闭，
     * 关闭后上下文预算改用字符估算，不影响循环正确性。
     */
    private boolean includeUsage = false;

    /**
     * 是否下发 reasoning_effort。
     *
     * 非推理模型或兼容网关可能拒绝该字段而返回 400，因此默认不发送，
     * 需要推理强度时显式开启。
     */
    private boolean sendReasoningEffort = false;

    /**
     * 是否下发 temperature。
     *
     * 部分推理模型只接受默认采样温度，传非默认值会返回 400；
     * 遇到这种情况可关闭该项，保留服务端默认值。
     */
    private boolean sendTemperature = true;

    public String getPromptsDir() {
      return promptsDir;
    }

    public void setPromptsDir(String promptsDir) {
      this.promptsDir = promptsDir;
    }

    public String getInternalToken() {
      return internalToken;
    }

    public void setInternalToken(String internalToken) {
      this.internalToken = internalToken;
    }

    public int getMaxSteps() {
      return maxSteps;
    }

    public void setMaxSteps(int maxSteps) {
      this.maxSteps = maxSteps;
    }

    public double getTemperature() {
      return temperature;
    }

    public void setTemperature(double temperature) {
      this.temperature = temperature;
    }

    public int getMaxOutputTokens() {
      return maxOutputTokens;
    }

    public void setMaxOutputTokens(int maxOutputTokens) {
      this.maxOutputTokens = maxOutputTokens;
    }

    public int getContextWindowTokens() {
      return contextWindowTokens;
    }

    public void setContextWindowTokens(int contextWindowTokens) {
      this.contextWindowTokens = contextWindowTokens;
    }

    public long getRequestTimeoutMs() {
      return requestTimeoutMs;
    }

    public void setRequestTimeoutMs(long requestTimeoutMs) {
      this.requestTimeoutMs = requestTimeoutMs;
    }

    public long getIdleTimeoutMs() {
      return idleTimeoutMs;
    }

    public void setIdleTimeoutMs(long idleTimeoutMs) {
      this.idleTimeoutMs = idleTimeoutMs;
    }

    public String getMaxTokensField() {
      return maxTokensField;
    }

    public void setMaxTokensField(String maxTokensField) {
      this.maxTokensField = maxTokensField;
    }

    public boolean isIncludeUsage() {
      return includeUsage;
    }

    public void setIncludeUsage(boolean includeUsage) {
      this.includeUsage = includeUsage;
    }

    public boolean isSendReasoningEffort() {
      return sendReasoningEffort;
    }

    public void setSendReasoningEffort(boolean sendReasoningEffort) {
      this.sendReasoningEffort = sendReasoningEffort;
    }

    public boolean isSendTemperature() {
      return sendTemperature;
    }

    public void setSendTemperature(boolean sendTemperature) {
      this.sendTemperature = sendTemperature;
    }
  }

  /** 以 system_agent 身份读取模型配置。 */
  public static class Backend {

    private String baseUrl = "http://localhost:8080";
    private String username = "system_agent";
    private String password = "agent123";
    private String role = "system_agent";
    private String serviceLoginToken = "";

    public String getBaseUrl() {
      return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
      this.baseUrl = baseUrl;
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

  /** backend 模型配置不可用时的兜底供应商配置。 */
  public static class Llm {

    private String baseUrl = "";
    private String apiKey = "";
    private String model = "";
    private String reasoningEffort = "";

    public String getBaseUrl() {
      return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
      this.baseUrl = baseUrl;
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
  }
}
