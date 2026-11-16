package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.tool.RuntimeTool;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 只读取当前作业快照的工具基类。
 *
 * 工具实例按请求创建并绑定快照，因此不需要在参数里传作业 ID，
 * 也不可能读到其他标注员的作业。
 */
public abstract class AbstractSnapshotTool implements RuntimeTool {

  protected final AssignmentSnapshot snapshot;
  protected final ObjectMapper objectMapper;

  private final ToolSchema schema;

  protected AbstractSnapshotTool(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      String name,
      String description,
      ObjectNode parameters
  ) {
    this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.schema = new ToolSchema(name, description, parameters);
  }

  /** 无参数工具的参数定义。 */
  protected static ObjectNode emptyParameters(ObjectMapper mapper) {
    ObjectNode parameters = mapper.createObjectNode();
    parameters.put("type", "object");
    parameters.putObject("properties");
    parameters.putArray("required");
    parameters.put("additionalProperties", false);
    return parameters;
  }

  @Override
  public final ToolSchema schema() {
    return schema;
  }

  @Override
  public boolean isAvailable(ToolExecutionContext context) {
    return context != null;
  }

  @Override
  public void validateArguments(JsonNode arguments) {
    if (arguments == null || !arguments.isObject()) {
      throw new IllegalArgumentException("arguments must be a JSON object");
    }
  }

  @Override
  public final CompletionStage<ToolExecutionResult> execute(
      String callId,
      JsonNode arguments,
      ToolExecutionContext context,
      CancellationToken cancellation
  ) {
    if (cancellation.isCancelled()) {
      return CompletableFuture.completedFuture(
          ToolExecutionResult.failure("TOOL_ABORTED", "Cancelled before tool execution")
      );
    }

    try {
      String payload = render(arguments, callId);
      return CompletableFuture.completedFuture(
          ToolExecutionResult.success(List.of(new TextBlock(payload)))
      );
    } catch (RuntimeException failure) {
      String detail = failure.getMessage() == null
          ? failure.getClass().getSimpleName()
          : failure.getMessage();
      return CompletableFuture.completedFuture(
          ToolExecutionResult.failure("TOOL_FAILED", schema.name() + ": " + detail)
      );
    }
  }

  /** 生成返回给模型的文本，通常是 JSON 字符串。 */
  protected abstract String render(JsonNode arguments);

  /**
   * 需要调用 ID 的工具覆盖这个方法（例如把结构化结果关联到界面卡片）。
   * 默认忽略调用 ID。
   */
  protected String render(JsonNode arguments, String callId) {
    return render(arguments);
  }

  protected String toJson(JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("failed to serialize tool result", failure);
    }
  }

  /** 超出上限时截断，并明确告知模型结果不完整。 */
  protected String truncate(String value, int maxLength) {
    if (value == null) {
      return "";
    }
    return value.length() <= maxLength ? value : value.substring(0, maxLength) + "...(truncated)";
  }
}
