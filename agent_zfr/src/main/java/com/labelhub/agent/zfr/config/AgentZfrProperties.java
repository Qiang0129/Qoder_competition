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

    /**
     * 标注规范（Skill）目录。
     *
     * 每个子目录放一个 SKILL.md，头部声明 name / description / whenToUse。
     * 目录不存在时视为没有配置规范，load_skill 不会注册。
     */
    private String skillsDir = "agent_zfr/skills";

    /**
     * 主动提问等待回答的最长时间。
     *
     * 超时后工具返回失败结果，模型带着「用户没回答」继续作答，
     * 不会让一次提问把整个会话挂死。
     */
    private long askUserTimeoutMs = 180000;

    /** backend 调用本服务时携带的内部令牌，为空表示不校验（仅本地调试可接受）。 */
    private String internalToken = "";

    /** 单轮请求允许的最大步骤数，包含最后一次直接回答；工具调用和主动提问都会消耗步骤。 */
    private int maxSteps = 10;
    private int maxParallelTools = 4;
    private java.util.List<String> enabledPlugins = new java.util.ArrayList<>(com.labelhub.agent.zfr.assistant.tool.AssistantRuntimePlugins.DEFAULTS);
    private java.util.List<String> runtimePlugins = new java.util.ArrayList<>(java.util.List.of("chat-completions", "compaction", "telemetry"));
    public java.util.List<String> getRuntimePlugins() { return java.util.List.copyOf(runtimePlugins); }
    public void setRuntimePlugins(java.util.List<String> value) { runtimePlugins = new java.util.ArrayList<>(value); }
    public int getMaxParallelTools() { return maxParallelTools; }
    public void setMaxParallelTools(int value) {
      if (value < 1 || value > 16) throw new IllegalArgumentException("maxParallelTools must be 1..16");
      maxParallelTools = value;
    }
    public java.util.List<String> getEnabledPlugins() { return java.util.List.copyOf(enabledPlugins); }
    public void setEnabledPlugins(java.util.List<String> value) { enabledPlugins = new java.util.ArrayList<>(value); }


    private double temperature = 0.2;

    private int maxOutputTokens = 1200;

    /** 估算上下文窗口大小，用于请求前压缩。 */
    private int contextWindowTokens = 32000;

    /**
     * 压缩时是否额外调用一次模型生成检查点摘要。
     *
     * 开启后保留关键规则、标注员纠正与未解决问题；调用失败、超时或输出为空时
     * 自动回退到确定性摘要，压缩本身不会让本轮请求失败。
     */
    private boolean llmCompaction = true;

    /** 摘要调用的输出上限：太小会丢事实，太大会再次挤占上下文。 */
    private int compactionMaxTokens = 800;

    /** 子 Agent 分工复核的预算。 */
    private Subagents subagents = new Subagents();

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
     * 用量统计完全依赖它：关闭后每轮仍能回答，但 token 事件为空，
     * 前端只能显示「本轮未统计」。因此默认开启；部分兼容网关不识别
     * stream_options 而直接返回 400，这种环境需要显式关掉。
     */
    private boolean includeUsage = true;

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

    /** 会话事件日志的落盘存储，关闭后回到每轮一个内存会话。 */
    private Session session = new Session();

    /** 运行中补充指令（Inbox）的排队上限与开关。 */
    private Inbox inbox = new Inbox();

    /** 超长工具结果的保存与读取。 */
    private ToolOutput toolOutput = new ToolOutput();

    /** OpenTelemetry 运行观察；默认关闭，关闭时不创建线程与网络传输。 */
    private Telemetry telemetry = new Telemetry();

    public String getPromptsDir() {
      return promptsDir;
    }

    public void setPromptsDir(String promptsDir) {
      this.promptsDir = promptsDir;
    }

    public String getSkillsDir() {
      return skillsDir;
    }

    public void setSkillsDir(String skillsDir) {
      this.skillsDir = skillsDir;
    }

    public long getAskUserTimeoutMs() {
      return askUserTimeoutMs;
    }

    public void setAskUserTimeoutMs(long askUserTimeoutMs) {
      this.askUserTimeoutMs = askUserTimeoutMs;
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

    public boolean isLlmCompaction() {
      return llmCompaction;
    }

    public void setLlmCompaction(boolean llmCompaction) {
      this.llmCompaction = llmCompaction;
    }

    public int getCompactionMaxTokens() {
      return compactionMaxTokens;
    }

    public void setCompactionMaxTokens(int compactionMaxTokens) {
      this.compactionMaxTokens = compactionMaxTokens;
    }

    public Subagents getSubagents() {
      return subagents;
    }

    public void setSubagents(Subagents subagents) {
      this.subagents = subagents;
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

    public Session getSession() {
      return session;
    }

    public void setSession(Session session) {
      this.session = session;
    }

    public Inbox getInbox() {
      return inbox;
    }

    public void setInbox(Inbox inbox) {
      this.inbox = inbox;
    }

    public ToolOutput getToolOutput() {
      return toolOutput;
    }

    public void setToolOutput(ToolOutput toolOutput) {
      this.toolOutput = toolOutput;
    }

    public Telemetry getTelemetry() {
      return telemetry;
    }

    public void setTelemetry(Telemetry telemetry) {
      this.telemetry = telemetry;
    }
  }

  /**
   * 运行中补充指令。
   *
   * 回复过程中再次发送的文字先入队，在下一个 ReAct 步骤边界领取；
   * 已经发出的模型请求保持原样，不会被中途改写。
   */
  public static class Inbox {

    /** 关闭后 "/steer" 直接拒绝，前端只能等本轮结束后再提问。 */
    private boolean enabled = true;

    /** 单轮最多排队多少条；与参考实现一致，避免无限堆积。 */
    private int maxPending = 16;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getMaxPending() {
      return maxPending;
    }

    public void setMaxPending(int maxPending) {
      this.maxPending = maxPending;
    }
  }

  /**
   * 超长工具结果的大小管理。
   *
   * 超过预算时只把「头尾预览 + 恢复地址」交给模型，全文另存文件；
   * 模型需要细节时调用 read_tool_result 分页读取。
   */
  public static class ToolOutput {

    /** 关闭后新结果不再缩略，但 read_tool_result 仍可读取历史会话的已保存结果。 */
    private boolean enabled = true;

    /** 全文保存目录；与会话日志同机，容器重建后需要保留该目录。 */
    private String dir = "agent_zfr/tool-results";

    /** 单条工具结果允许内联的估算 token；0 表示关闭缩略。 */
    private int maxInlineTokens = 4096;

    /** read_tool_result 单页最多返回的 Unicode 码点数。 */
    private int maxReadCharacters = 4096;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public String getDir() {
      return dir;
    }

    public void setDir(String dir) {
      this.dir = dir;
    }

    public int getMaxInlineTokens() {
      return maxInlineTokens;
    }

    public void setMaxInlineTokens(int maxInlineTokens) {
      this.maxInlineTokens = maxInlineTokens;
    }

    public int getMaxReadCharacters() {
      return maxReadCharacters;
    }

    public void setMaxReadCharacters(int maxReadCharacters) {
      this.maxReadCharacters = maxReadCharacters;
    }
  }

  /** OTLP 导出参数；纯环境变量驱动，不注册全局 OTel Provider。 */
  public static class Telemetry {

    private boolean enabled = false;

    private String serviceName = "labelhub-agent-zfr";

    /** Collector 基础地址；每 30s 导出一次指标，Trace 异步批量导出。 */
    private String endpoint = "http://127.0.0.1:4318";

    /** 显式覆盖时必须是完整的 /v1/traces 或 /v1/metrics 地址。 */
    private String tracesEndpoint = "";

    private String metricsEndpoint = "";

    /** 只影响 Trace；指标始终采集。 */
    private double sampleRatio = 1.0d;

    private long metricIntervalMs = 30000L;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public String getServiceName() {
      return serviceName;
    }

    public void setServiceName(String serviceName) {
      this.serviceName = serviceName;
    }

    public String getEndpoint() {
      return endpoint;
    }

    public void setEndpoint(String endpoint) {
      this.endpoint = endpoint;
    }

    public String getTracesEndpoint() {
      return tracesEndpoint;
    }

    public void setTracesEndpoint(String tracesEndpoint) {
      this.tracesEndpoint = tracesEndpoint;
    }

    public String getMetricsEndpoint() {
      return metricsEndpoint;
    }

    public void setMetricsEndpoint(String metricsEndpoint) {
      this.metricsEndpoint = metricsEndpoint;
    }

    public double getSampleRatio() {
      return sampleRatio;
    }

    public void setSampleRatio(double sampleRatio) {
      this.sampleRatio = sampleRatio;
    }

    public long getMetricIntervalMs() {
      return metricIntervalMs;
    }

    public void setMetricIntervalMs(long metricIntervalMs) {
      this.metricIntervalMs = metricIntervalMs;
    }
  }

  /**
   * 子 Agent 分工复核的预算。
   *
   * 与 gode-harness 的作用域文档一致：一次派发同时受运行次数、并发数、
   * 单个角色的步骤与工具调用数、以及整体耗时约束，避免复核把主请求拖长或放大成本。
   */
  public static class Subagents {

    /** 关闭后 delegate_review 不会注册，主助手回到单线程自查。 */
    private boolean enabled = true;

    /** 同时运行的子 Agent 数；超出的派发会等待，等不到就按预算耗尽跳过。 */
    private int maxConcurrent = 2;

    /** 一轮对话最多派发几次子 Agent。 */
    private int maxRunsPerTurn = 3;

    /** 每个角色共用的单次步骤上限，包含读取工具和最后提交结构化结论的步骤。 */
    private int maxStepsPerRun = 8;

    /** 单个子 Agent 的工具调用上限，超出后返回 TOOL_BUDGET_EXCEEDED。 */
    private int maxToolCallsPerRun = 6;

    /** 一次派发的整体时间上限，超时后取消仍在运行的子 Agent。 */
    private long timeoutMs = 90000;

    /** 子 Agent 单次模型请求的输出上限，实际取与主配置的较小值。 */
    private int maxOutputTokens = 600;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public int getMaxConcurrent() {
      return maxConcurrent;
    }

    public void setMaxConcurrent(int maxConcurrent) {
      this.maxConcurrent = maxConcurrent;
    }

    public int getMaxRunsPerTurn() {
      return maxRunsPerTurn;
    }

    public void setMaxRunsPerTurn(int maxRunsPerTurn) {
      this.maxRunsPerTurn = maxRunsPerTurn;
    }

    public int getMaxStepsPerRun() {
      return maxStepsPerRun;
    }

    public void setMaxStepsPerRun(int maxStepsPerRun) {
      this.maxStepsPerRun = maxStepsPerRun;
    }

    public int getMaxToolCallsPerRun() {
      return maxToolCallsPerRun;
    }

    public void setMaxToolCallsPerRun(int maxToolCallsPerRun) {
      this.maxToolCallsPerRun = maxToolCallsPerRun;
    }

    public long getTimeoutMs() {
      return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
      this.timeoutMs = timeoutMs;
    }

    public int getMaxOutputTokens() {
      return maxOutputTokens;
    }

    public void setMaxOutputTokens(int maxOutputTokens) {
      this.maxOutputTokens = maxOutputTokens;
    }
  }

  /**
   * 会话持久化配置。
   *
   * agent_zfr 自己维护一个连接池，只访问 agent_sessions / agent_session_events 两张表，
   * 不读取其他业务表；backend 仍然持有唯一的业务写入口。
   */
  public static class Session {

    /** 关闭后不创建数据源，会话只保存在内存中。 */
    private boolean enabled = true;

    private String url = "jdbc:mysql://127.0.0.1:3306/labelhub";

    private String username = "root";

    private String password = "";

    /** 会话写入是低频小事务，连接池不需要大。 */
    private int maxPoolSize = 4;

    private long connectionTimeoutMs = 3000;

    public boolean isEnabled() {
      return enabled;
    }

    public void setEnabled(boolean enabled) {
      this.enabled = enabled;
    }

    public String getUrl() {
      return url;
    }

    public void setUrl(String url) {
      this.url = url;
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

    public int getMaxPoolSize() {
      return maxPoolSize;
    }

    public void setMaxPoolSize(int maxPoolSize) {
      this.maxPoolSize = maxPoolSize;
    }

    public long getConnectionTimeoutMs() {
      return connectionTimeoutMs;
    }

    public void setConnectionTimeoutMs(long connectionTimeoutMs) {
      this.connectionTimeoutMs = connectionTimeoutMs;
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
