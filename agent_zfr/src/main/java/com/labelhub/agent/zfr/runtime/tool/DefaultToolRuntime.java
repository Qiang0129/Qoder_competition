package com.labelhub.agent.zfr.runtime.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.IToolRuntimePort;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 基础工具运行层。
 * 负责工具查找、权限检查、参数解析校验以及执行派发。
 */
public final class DefaultToolRuntime implements IToolRuntimePort {

  private final InMemoryToolRegistry registry;

  private final ObjectReader argumentReader;

  /** 调用者能力约束；未配置时全部允许。 */
  private final ToolAccessPolicy accessPolicy;
  private final com.labelhub.agent.zfr.runtime.tool.intercept.ToolExecutionPipeline pipeline;

  public DefaultToolRuntime(InMemoryToolRegistry registry, ObjectMapper objectMapper) {
    this(registry, objectMapper, ToolAccessPolicy.ALLOW_ALL);
  }

  /** 带访问策略的构造：工具列表展示与执行前都会按策略过滤。 */
  public DefaultToolRuntime(
      InMemoryToolRegistry registry,
      ObjectMapper objectMapper,
      ToolAccessPolicy accessPolicy
  ) {
    this(registry, objectMapper, accessPolicy, List.of());
  }

  public DefaultToolRuntime(InMemoryToolRegistry registry, ObjectMapper objectMapper, ToolAccessPolicy accessPolicy,
      List<com.labelhub.agent.zfr.runtime.tool.intercept.ToolExecutionInterceptor> policies) {
    this.pipeline = new com.labelhub.agent.zfr.runtime.tool.intercept.ToolExecutionPipeline(policies);
    this.registry = Objects.requireNonNull(registry, "registry");
    this.accessPolicy = Objects.requireNonNull(accessPolicy, "accessPolicy");
    Objects.requireNonNull(objectMapper, "objectMapper");

    // 使用独立配置，不修改外部传进来的 ObjectMapper。
    argumentReader = objectMapper.copy()
        .reader()
        .with(
            DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
            DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY
        );
  }

  /** 只向模型提供当前上下文允许使用的工具。 */
  @Override
  public List<ToolSchema> schemas(ToolExecutionContext context) {
    Objects.requireNonNull(context, "context");

    return registry.all().stream()
        .filter(tool -> accessPolicy.allows(tool.schema().name()))
        .filter(tool -> tool.isAvailable(context))
        .map(RuntimeTool::schema)
        .toList();
  }

  /** 执行一次工具调用。 */
  @Override
  public CompletionStage<ToolExecutionResult> execute(
      ToolCallBlock call,
      ToolExecutionContext context,
      CancellationToken cancellation
  ) {
    return plan(call, context, cancellation).execute();
  }

  @Override
  public ToolCallPlan plan(ToolCallBlock call, ToolExecutionContext context, CancellationToken cancellation) {
    try { return validatedPlan(call, context, cancellation); }
    catch (RuntimeException failure) { return rejected("TOOL_PRE_INTERCEPTOR_FAILED", "工具校验失败，未启动工具"); }
  }

  private ToolCallPlan validatedPlan(ToolCallBlock call, ToolExecutionContext context, CancellationToken cancellation) {
    Objects.requireNonNull(call); Objects.requireNonNull(context); Objects.requireNonNull(cancellation);
    if (cancellation.isCancelled()) return rejected("TOOL_ABORTED_BEFORE_DISPATCH", "已取消，工具未启动");
    RuntimeTool tool = registry.lookup(call.name()).orElse(null);
    if (tool == null) return rejected("UNKNOWN_TOOL", "未知工具");
    if (!accessPolicy.allows(call.name()) || !tool.isAvailable(context)) return rejected("TOOL_NOT_ALLOWED", "工具未授权");
    JsonNode arguments;
    try { arguments = argumentReader.readTree(call.arguments()); }
    catch (JsonProcessingException invalid) { return rejected("INVALID_TOOL_ARGUMENTS", "参数必须是单个 JSON 对象"); }
    if (arguments == null || !arguments.isObject()) return rejected("INVALID_TOOL_ARGUMENTS", "参数必须是 JSON 对象");
    try { tool.validateArguments(arguments); }
    catch (IllegalArgumentException invalid) { return rejected("INVALID_TOOL_ARGUMENTS", invalid.getMessage()); }
    boolean parallel;
    try { parallel = tool.isConcurrencySafe(arguments.deepCopy()); }
    catch (RuntimeException invalid) { parallel = false; }
    var invocation = new com.labelhub.agent.zfr.runtime.tool.intercept.ToolInvocation(call, arguments, context, cancellation);
    return new ToolCallPlan(parallel, () -> pipeline.prepare(invocation, tool,
        () -> registry.lookup(call.name()).orElse(null) == tool
            && accessPolicy.allows(call.name()) && tool.isAvailable(context)));
  }

  private static ToolCallPlan rejected(String code, String message) {
    return ToolCallPlan.exclusive(() -> failure(code, message));
  }

  /** 将可明确判断的失败包装为已经完成的异步结果。 */
  private static CompletionStage<ToolExecutionResult> failure(String code, String message) {
    return CompletableFuture.completedFuture(
        ToolExecutionResult.failure(code, code + ": " + message)
    );
  }
}
