package com.labelhub.agent.zfr.runtime.tool.output;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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
 * 按需读取本会话已保存的工具正文。
 *
 * 只接受 outputId，不接受文件路径：会话身份来自运行层注入的上下文，
 * 而不是模型生成的参数，因此「读片段」不会变成任意文件读取。
 * 单页大小固定上限，避免模型用一个超大 limit 把存储层和上下文一起拖垮。
 */
public final class ReadToolResultTool implements RuntimeTool {

  public static final String NAME = ToolResultSizePolicy.READ_TOOL;

  private static final String OUTPUT_ID_PATTERN =
      "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";

  private static final String DESCRIPTION =
      "按需分页读取当前会话中已保存的超长工具正文。只读，不产生任何写入。"
          + "只在缩略提示存在时使用；不要一次性遍历所有页，只取解决当前问题所需的片段。";

  private final IToolOutputStore store;

  private final int maxCharacters;

  private final ToolSchema schema;

  public ReadToolResultTool(IToolOutputStore store, ObjectMapper objectMapper, int maxCharacters) {
    if (maxCharacters < 1) {
      throw new IllegalArgumentException("read page size must be positive");
    }

    this.store = Objects.requireNonNull(store, "store");
    this.maxCharacters = maxCharacters;
    this.schema = new ToolSchema(NAME, DESCRIPTION, parameters(objectMapper, maxCharacters));
  }

  @Override
  public boolean isConcurrencySafe(JsonNode arguments) { return true; }

  @Override
  public ToolSchema schema() {
    return schema;
  }

  @Override
  public boolean isAvailable(ToolExecutionContext context) {
    return true;
  }

  @Override
  public void validateArguments(JsonNode arguments) {
    arguments.fieldNames().forEachRemaining(name -> {
      if (!List.of("outputId", "offset", "limit").contains(name)) {
        throw new IllegalArgumentException("不支持的读取参数: " + name);
      }
    });

    JsonNode outputId = arguments.path("outputId");

    if (!outputId.isTextual() || !outputId.asText().matches(OUTPUT_ID_PATTERN)) {
      throw new IllegalArgumentException("需要缩略提示中的真实 outputId");
    }

    JsonNode offset = arguments.path("offset");

    if (!offset.isMissingNode()
        && (!offset.isIntegralNumber() || !offset.canConvertToLong() || offset.asLong() < 0)) {
      throw new IllegalArgumentException("offset 必须为非负整数");
    }

    JsonNode limit = arguments.path("limit");

    if (!limit.isMissingNode()
        && (!limit.isIntegralNumber()
            || !limit.canConvertToInt()
            || limit.asInt() < 1
            || limit.asInt() > maxCharacters)) {
      throw new IllegalArgumentException("limit 超出本次允许的读取范围");
    }
  }

  @Override
  public CompletionStage<ToolExecutionResult> execute(
      String callId,
      JsonNode arguments,
      ToolExecutionContext context,
      CancellationToken cancellation
  ) {
    cancellation.throwIfCancelled();

    String outputId = arguments.path("outputId").asText();
    long offset = arguments.path("offset").asLong(0L);
    int limit = arguments.path("limit").asInt(maxCharacters);

    try {
      IToolOutputStore.Page page = store.readText(context.sessionId(), outputId, offset, limit);

      String header = "tool-output:" + page.outputId()
          + "\noffset=" + page.offset()
          + ", nextOffset=" + page.nextOffset()
          + ", totalCharacters=" + page.totalCharacters()
          + ", hasMore=" + page.hasMore()
          + "\n--- 正文片段 ---\n";

      return CompletableFuture.completedFuture(
          ToolExecutionResult.success(List.of(new TextBlock(header + page.text()))));
    } catch (RuntimeException failure) {
      // 会话不匹配、偏移越界、文件缺失都归为同一类：不要把原因细节回显给模型。
      return CompletableFuture.completedFuture(ToolExecutionResult.failure(
          "TOOL_OUTPUT_UNAVAILABLE",
          "TOOL_OUTPUT_UNAVAILABLE: 本会话的结果不存在、偏移超限或已不可读取；"
              + "不要为了取全文重复执行原工具"));
    }
  }

  private static ObjectNode parameters(ObjectMapper objectMapper, int maxCharacters) {
    ObjectNode parameters = objectMapper.createObjectNode();
    parameters.put("type", "object");
    parameters.put("additionalProperties", false);

    ObjectNode properties = parameters.putObject("properties");
    properties.putObject("outputId")
        .put("type", "string")
        .put("description", "缩略提示给出的真实结果 ID，不能填路径或其他会话的 ID");
    properties.putObject("offset")
        .put("type", "integer")
        .put("minimum", 0)
        .put("description", "Unicode 码点偏移，默认 0；下一页使用返回的 nextOffset");
    properties.putObject("limit")
        .put("type", "integer")
        .put("minimum", 1)
        .put("maximum", maxCharacters)
        .put("description", "本次最多读取的码点数，默认取上限");

    parameters.putArray("required").add("outputId");
    return parameters;
  }
}
