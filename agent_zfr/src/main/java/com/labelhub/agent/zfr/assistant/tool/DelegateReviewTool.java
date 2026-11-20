package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.permission.AssistantToolScope;
import com.labelhub.agent.zfr.assistant.subagent.AssistantSubagentService;
import com.labelhub.agent.zfr.assistant.subagent.SubagentBudget;
import com.labelhub.agent.zfr.assistant.subagent.SubagentProfile;
import com.labelhub.agent.zfr.assistant.subagent.SubagentResult;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.TokenUsageTotals;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.runtime.tool.RuntimeTool;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 主助手把一次复核派给若干只读子 Agent，并拿回结构化结论。
 *
 * 这个工具只负责「派发 + 汇总」：
 *   - 子 Agent 的工具作用域从主作用域收窄，权限只保留只读；
 *   - 并发、运行次数、步骤、工具调用与总耗时都由 {@link SubagentBudget} 约束；
 *   - 返回给主助手的是紧凑结论，不是子 Agent 的完整对话，避免上下文二次膨胀。
 *
 * 子 Agent 永远不直接面对标注员，最终措辞和待确认卡片仍由主助手负责。
 *
 * 子会话的 token 用量也要写回父会话：子 Agent 的模型调用发生在自己的日志里，
 * 不合并的话「本次对话花了多少」会严重低估。
 */
public final class DelegateReviewTool implements RuntimeTool {

  private static final System.Logger LOG =
      System.getLogger(DelegateReviewTool.class.getName());

  public static final String NAME = "delegate_review";

  /** 一次派发最多覆盖的角色数：与默认分工一致。 */
  private static final int MAX_CHECKS = 3;

  private static final int MAX_NOTE_LENGTH = 500;

  /** 汇总文本上限：子 Agent 再多也不能把父上下文再次撑满。 */
  private static final int MAX_RESULT_CHARS = 6000;

  private final AssignmentSnapshot snapshot;
  private final ObjectMapper objectMapper;
  private final AssistantSubagentService subagents;
  private final AssistantToolScope parentScope;
  private final SubagentBudget budget;
  private final String labelerId;
  private final SessionLog parentSession;
  private final ToolSchema schema;

  public DelegateReviewTool(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantSubagentService subagents,
      AssistantToolScope parentScope,
      SubagentBudget budget,
      String labelerId,
      SessionLog parentSession
  ) {
    this.snapshot = Objects.requireNonNull(snapshot, "snapshot");
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.subagents = Objects.requireNonNull(subagents, "subagents");
    this.parentScope = Objects.requireNonNull(parentScope, "parentScope");
    this.budget = Objects.requireNonNull(budget, "budget");
    this.labelerId = labelerId;
    this.parentSession = parentSession;
    this.schema = new ToolSchema(
        NAME,
        "把当前作业派给只读子 Agent 复核，并拿回结构化结论。"
            + "checks 取 spec（规范符合性）/ field（字段一致性）/ evidence（证据充分性），"
            + "缺省为三者全选；note 可写一句检查重点。"
            + "子 Agent 只看不改，也不会替你回复标注员：拿到结论后必须由你自己汇总作答，"
            + "不要粘贴原文，也不要说已修改草稿或已保存规范。",
        parametersSchema()
    );
  }

  @Override
  public long timeoutMs(JsonNode arguments) { return budget.timeoutMs(); }

  @Override
  public ToolSchema schema() {
    return schema;
  }

  @Override
  public boolean isAvailable(ToolExecutionContext context) {
    return context != null && budget.remainingRuns() > 0;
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
      return completed(ToolExecutionResult.failure(
          "DELEGATE_ABORTED", "DELEGATE_ABORTED: 本次对话已中断，未派发子 Agent"));
    }

    List<SubagentProfile> profiles;
    String note;

    try {
      Request request = parse(arguments);
      profiles = request.profiles();
      note = request.note();
    } catch (IllegalArgumentException invalid) {
      return completed(ToolExecutionResult.failure(
          "INVALID_TOOL_ARGUMENTS", "INVALID_TOOL_ARGUMENTS: " + invalid.getMessage()));
    }

    if (profiles.isEmpty()) {
      return completed(ToolExecutionResult.failure(
          "NO_SUBAGENT", "NO_SUBAGENT: 没有可用的复核角色"));
    }

    List<SubagentResult> results;

    try {
      results = subagents.review(
          snapshot, labelerId, parentScope, profiles, budget, note, cancellation);
    } catch (RuntimeException failure) {
      // 预算/取消之外的意外错误：按普通失败返回，让模型自己决定是否继续排查。
      return completed(ToolExecutionResult.failure(
          "DELEGATE_FAILED",
          "DELEGATE_FAILED: " + messageOf(failure)));
    }

    if (results.isEmpty()) {
      return completed(ToolExecutionResult.failure(
          "NO_SUBAGENT", "NO_SUBAGENT: 子 Agent 没有返回结论"));
    }

    recordUsage(context, results);

    return completed(ToolExecutionResult.success(
        List.of(new TextBlock(render(results)))));
  }

  /**
   * 把每个子会话的用量写回父会话。
   *
   * 只写带用量的结果：未派发、未成功启动的子 Agent 没有消耗，不补零事件。
   * 写入失败只影响统计，不影响本次复核结论。
   */
  private void recordUsage(ToolExecutionContext context, List<SubagentResult> results) {
    if (parentSession == null || context == null) {
      return;
    }

    for (SubagentResult result : results) {
      if (result.sessionId() == null || !result.usage().tracked()) {
        continue;
      }

      try {
        parentSession.append(new SessionEventData.SubagentUsage(
            context.turn(),
            context.step(),
            result.profileId(),
            result.sessionId(),
            result.status(),
            result.usage()
        ));
      } catch (RuntimeException failure) {
        LOG.log(System.Logger.Level.WARNING,
            "subagent usage not recorded: " + failure.getMessage());
      }
    }
  }

  private String render(List<SubagentResult> results) {
    StringBuilder builder = new StringBuilder();
    builder.append("### 子 Agent 检查结果（只读，供你汇总）\n");
    builder.append("本轮派发 ").append(results.size()).append(" 个角色；剩余可派发次数：")
        .append(budget.remainingRuns()).append('\n');

    StringBuilder statuses = new StringBuilder();
    for (SubagentResult result : results) {
      if (!statuses.isEmpty()) {
        statuses.append("、");
      }
      statuses.append(result.profileId()).append('=').append(result.status());
    }
    String status = statuses.toString();
    builder.append("状态概览：").append(status).append('\n');

    TokenUsageTotals usage = TokenUsageTotals.EMPTY;

    for (SubagentResult result : results) {
      usage = usage.merge(result.usage());
    }

    if (usage.tracked()) {
      builder.append("子 Agent 合计 token：输入 ")
          .append(usage.inputTokens())
          .append(" / 输出 ")
          .append(usage.outputTokens())
          .append(" / 合计 ")
          .append(usage.totalTokens())
          .append('\n');
    }

    builder.append('\n');

    for (SubagentResult result : results) {
      builder.append(result.render()).append('\n');
    }

    builder.append("汇总要求：\n")
        .append("- 用你自己的话给出结论，不要逐字粘贴上面的原文。\n")
        .append("- 只陈述检查结果；子 Agent 没有写入能力，"
            + "不得声称已修改草稿、已保存规范或已提交字段建议。\n")
        .append("- 结论冲突时说明冲突点，并优先采信有工具事实支撑的一方；")
        .append("没有工具依据的部分明确标注为推断。\n")
        .append("- 状态为 skipped / timeout / error 的角色只是没查成，不等于检查通过。\n");

    return truncate(builder.toString().strip(), MAX_RESULT_CHARS);
  }

  private Request parse(JsonNode arguments) {
    if (arguments == null || !arguments.isObject()) {
      throw new IllegalArgumentException("arguments must be a JSON object");
    }

    List<SubagentProfile> selected = new ArrayList<>();

    for (String check : strings(arguments.path("checks"))) {
      SubagentProfile profile = SubagentProfile.byId(check).orElse(null);

      if (profile == null || selected.contains(profile) || selected.size() == MAX_CHECKS) {
        continue;
      }
      selected.add(profile);
    }

    // 未指定或全部无法识别时按默认分工全量派发，避免模型因一次拼写错误白跑一轮。
    if (selected.isEmpty()) {
      selected = SubagentProfile.defaults();
    }

    String note = arguments.path("note").asText("").trim();

    if (note.length() > MAX_NOTE_LENGTH) {
      note = note.substring(0, MAX_NOTE_LENGTH);
    }

    return new Request(List.copyOf(selected), note);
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
    }

    return values;
  }

  private ObjectNode parametersSchema() {
    ObjectNode parameters = objectMapper.createObjectNode();
    parameters.put("type", "object");

    ObjectNode properties = parameters.putObject("properties");

    ObjectNode checks = properties.putObject("checks");
    checks.put("type", "array");
    checks.put("maxItems", MAX_CHECKS);
    checks.put("description", "要派发的复核角色；缺省为三者全选");
    ObjectNode items = checks.putObject("items");
    items.put("type", "string");
    ArrayNode options = items.putArray("enum");
    options.add(SubagentProfile.SPEC_ID);
    options.add(SubagentProfile.FIELD_ID);
    options.add(SubagentProfile.EVIDENCE_ID);

    properties.putObject("note")
        .put("type", "string")
        .put("description", "给子 Agent 的一句检查重点，可为空");

    parameters.putArray("required");
    parameters.put("additionalProperties", false);
    return parameters;
  }

  private static CompletionStage<ToolExecutionResult> completed(ToolExecutionResult result) {
    return CompletableFuture.completedFuture(result);
  }

  private static String messageOf(Throwable failure) {
    if (failure == null) {
      return "unknown";
    }

    String message = failure.getMessage();

    return message == null || message.isBlank()
        ? failure.getClass().getSimpleName()
        : message;
  }

  private static String truncate(String value, int maxLength) {
    return value.length() <= maxLength ? value : value.substring(0, maxLength) + "…";
  }

  /** 解析后的一次派发请求。 */
  private record Request(List<SubagentProfile> profiles, String note) {}
}
