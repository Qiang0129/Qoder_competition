package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.subagent.SubagentFindings;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.tool.RuntimeTool;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 子 Agent 提交结构化检查结论。
 *
 * 只有子 Agent 的运行时会注册这个工具：主助手看到的是 delegate_review 的汇总结果，
 * 不直接接触子 Agent 的提交协议。提交成功后立刻结束本轮，避免子 Agent
 * 在给出结论后继续消耗步骤和工具预算。
 */
public final class SubmitFindingsTool implements RuntimeTool {

  public static final String NAME = "submit_findings";

  private static final int MAX_ITEMS = 8;

  private final ObjectMapper objectMapper;
  private final AtomicReference<SubagentFindings> sink;
  private final ToolSchema schema;

  public SubmitFindingsTool(
      ObjectMapper objectMapper,
      AtomicReference<SubagentFindings> sink
  ) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.sink = Objects.requireNonNull(sink, "sink");
    this.schema = new ToolSchema(
        NAME,
        "提交本次检查的结构化结论并结束执行。"
            + "status 取 pass（通过）/ warn（有风险）/ fail（未通过）；"
            + "summary 用一句话说明结论；findings 写具体发现；suggestions 写修改建议。"
            + "信息足够时立即调用，不要重复检查同一件事。",
        parametersSchema()
    );
  }

  @Override
  public ToolSchema schema() {
    return schema;
  }

  @Override
  public boolean isAvailable(ToolExecutionContext context) {
    return context != null;
  }

  @Override
  public void validateArguments(JsonNode arguments) {
    parse(arguments);
  }

  @Override
  public CompletionStage<ToolExecutionResult> execute(
      String callId,
      JsonNode arguments,
      ToolExecutionContext context,
      CancellationToken cancellation
  ) {
    if (cancellation != null && cancellation.isCancelled()) {
      return CompletableFuture.completedFuture(ToolExecutionResult.failure(
          "SUBMIT_ABORTED", "SUBMIT_ABORTED: 本次执行已取消"));
    }

    SubagentFindings value;

    try {
      value = parse(arguments);
    } catch (IllegalArgumentException invalid) {
      return CompletableFuture.completedFuture(ToolExecutionResult.failure(
          "INVALID_FINDINGS",
          "INVALID_FINDINGS: " + invalid.getMessage()));
    }

    sink.set(value);

    return CompletableFuture.completedFuture(new ToolExecutionResult(
        List.of(new TextBlock("检查结论已提交，等待主助手汇总。")),
        false,
        null,
        List.of(),
        true
    ));
  }

  private SubagentFindings parse(JsonNode arguments) {
    if (arguments == null || !arguments.isObject()) {
      throw new IllegalArgumentException("arguments must be a JSON object");
    }

    String status = arguments.path("status").asText("");
    String summary = arguments.path("summary").asText("");

    return SubagentFindings.from(
        status,
        summary,
        strings(arguments.path("findings")),
        strings(arguments.path("suggestions"))
    );
  }

  private static List<String> strings(JsonNode node) {
    if (!node.isArray()) {
      return List.of();
    }

    List<String> values = new ArrayList<>();

    for (JsonNode item : node) {
      if (item.isTextual()) {
        values.add(item.asText());
      }
      if (values.size() == MAX_ITEMS) {
        break;
      }
    }

    return values;
  }

  private ObjectNode parametersSchema() {
    ObjectNode parameters = objectMapper.createObjectNode();
    parameters.put("type", "object");

    ObjectNode properties = parameters.putObject("properties");

    ObjectNode status = properties.putObject("status");
    status.put("type", "string");
    status.putArray("enum").add("pass").add("warn").add("fail");
    status.put("description", "整体结论：pass 通过 / warn 有风险 / fail 未通过");

    properties.putObject("summary")
        .put("type", "string")
        .put("description", "一句话结论，不超过 200 字");

    ObjectNode findings = properties.putObject("findings");
    findings.put("type", "array");
    findings.put("maxItems", MAX_ITEMS);
    findings.put("description", "具体发现，每条一句；没有则传空数组");
    findings.putObject("items").put("type", "string");

    ObjectNode suggestions = properties.putObject("suggestions");
    suggestions.put("type", "array");
    suggestions.put("maxItems", MAX_ITEMS);
    suggestions.put("description", "修改建议，每条一句；没有则传空数组");
    suggestions.putObject("items").put("type", "string");

    ArrayNode required = parameters.putArray("required");
    required.add("status");
    required.add("summary");

    parameters.put("additionalProperties", false);
    return parameters;
  }
}
