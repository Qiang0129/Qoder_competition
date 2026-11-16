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

  public DefaultToolRuntime(InMemoryToolRegistry registry, ObjectMapper objectMapper) {
    this(registry, objectMapper, ToolAccessPolicy.ALLOW_ALL);
  }

  /** 带访问策略的构造：工具列表展示与执行前都会按策略过滤。 */
  public DefaultToolRuntime(
      InMemoryToolRegistry registry,
      ObjectMapper objectMapper,
      ToolAccessPolicy accessPolicy
  ) {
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
    Objects.requireNonNull(call, "call");
    Objects.requireNonNull(context, "context");
    Objects.requireNonNull(cancellation, "cancellation");

    try {
      // 1. 已取消时，不启动工具。
      if (cancellation.isCancelled()) {
        return failure("TOOL_ABORTED_BEFORE_DISPATCH", "Cancelled before tool dispatch");
      }

      // 2. 根据名称查找具体工具。
      RuntimeTool tool = registry.lookup(call.name()).orElse(null);

      if (tool == null) {
        return failure("UNKNOWN_TOOL", "No registered tool named: " + call.name());
      }

      // 3. 执行时独立检查权限，不能只依赖展示过的工具列表。
      if (!accessPolicy.allows(call.name())) {
        return failure("TOOL_NOT_ALLOWED", "This tool is not granted to the caller");
      }

      if (!tool.isAvailable(context)) {
        return failure("TOOL_NOT_ALLOWED", "This tool is not available in the current context");
      }

      // 4. 将模型提供的参数字符串解析为 JSON。
      JsonNode arguments;

      try {
        arguments = argumentReader.readTree(call.arguments());
      } catch (JsonProcessingException invalidJson) {
        return failure(
            "INVALID_TOOL_ARGUMENTS",
            "Arguments must contain exactly one valid JSON object"
        );
      }

      // 当前运行层约定：工具参数必须是 JSON 对象。
      if (arguments == null || !arguments.isObject()) {
        return failure("INVALID_TOOL_ARGUMENTS", "Tool arguments must be a JSON object");
      }

      // 5. 检查具体字段、类型和业务约束。
      try {
        tool.validateArguments(arguments);
      } catch (IllegalArgumentException invalidArguments) {
        String message = invalidArguments.getMessage();

        return failure(
            "INVALID_TOOL_ARGUMENTS",
            message != null ? message : "Tool argument validation failed"
        );
      }

      // 6. 参数检查期间可能发生取消；再确认一次权限，避免使用过期的判断。
      if (cancellation.isCancelled()) {
        return failure("TOOL_ABORTED_BEFORE_DISPATCH", "Cancelled before tool dispatch");
      }

      if (!tool.isAvailable(context)) {
        return failure("TOOL_NOT_ALLOWED", "Tool access is no longer allowed");
      }

      if (!accessPolicy.allows(call.name())) {
        return failure("TOOL_NOT_ALLOWED", "Tool access is no longer allowed");
      }

      // 7. 真正派发工具执行。
      return Objects.requireNonNull(
          tool.execute(call.id(), arguments, context, cancellation),
          "tool.execute returned null"
      ).thenApply(result -> Objects.requireNonNull(
          result,
          "Tool execution result must not be null"
      ));

    } catch (RuntimeException failure) {
      // 已派发的调用可能产生副作用，不能假定没有执行。
      return CompletableFuture.failedFuture(failure);
    }
  }

  /** 将可明确判断的失败包装为已经完成的异步结果。 */
  private static CompletionStage<ToolExecutionResult> failure(String code, String message) {
    return CompletableFuture.completedFuture(
        ToolExecutionResult.failure(code, code + ": " + message)
    );
  }
}
