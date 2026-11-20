package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.permission.AssistantToolScope;
import com.labelhub.agent.zfr.assistant.subagent.*;
import com.labelhub.agent.zfr.runtime.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.runtime.tool.*;
import java.util.*;
import java.util.concurrent.*;

/** 异步子任务控制与完成轮次 Fork；身份和作用域从后端上下文绑定。 */
public final class ManagedSubagentTool implements RuntimeTool {
  private final ManagedSubagentTasks tasks;
  private final SessionLog parent;
  private final AssignmentSnapshot snapshot;
  private final String owner;
  private final AssistantToolScope scope;
  private final SubagentBudget budget;
  private final ObjectMapper mapper;
  private final boolean fork;
  private final CancellationToken parentCancellation;
  private final CompletedTurnSeed seed;
  private final ToolSchema schema;
  public ManagedSubagentTool(ManagedSubagentTasks tasks, SessionLog parent, AssignmentSnapshot snapshot,
      String owner, AssistantToolScope scope, SubagentBudget budget, ObjectMapper mapper, boolean fork, CancellationToken parentCancellation) {
    this(tasks, parent, snapshot, owner, scope, budget, mapper, fork, parentCancellation, CompletedTurnSeed.capture(parent));
  }
  public ManagedSubagentTool(ManagedSubagentTasks tasks, SessionLog parent, AssignmentSnapshot snapshot,
      String owner, AssistantToolScope scope, SubagentBudget budget, ObjectMapper mapper, boolean fork,
      CancellationToken parentCancellation, CompletedTurnSeed seed) {
    this.tasks=tasks; this.parent=parent; this.snapshot=snapshot; this.owner=owner;
    this.scope=scope; this.budget=budget; this.mapper=mapper; this.fork=fork;
    this.parentCancellation = Objects.requireNonNull(parentCancellation);
    this.seed = seed;
    ObjectNode params = mapper.createObjectNode().put("type", "object").put("additionalProperties", false);
    var props = params.putObject("properties");
    props.putObject("profile").put("type", "string").putArray("enum").add("spec").add("field").add("evidence");
    props.putObject("task").put("type", "string").put("maxLength", 2000);
    if (!fork) {
      props.putObject("action").put("type", "string").putArray("enum").add("spawn").add("list").add("wait").add("send").add("cancel");
      props.putObject("taskId").put("type", "string");
      props.putObject("waitMs").put("type", "integer").put("minimum", 0).put("maximum", 30000);
      params.putArray("required").add("action");
    } else params.putArray("required").add("profile").add("task");
    schema = new ToolSchema(fork ? "fork_agent" : "subagent", fork
        ? "创建继承此前已结束轮次资料的只读复核子任务；当前轮资料必须在 task 中补充。返回 taskId，后续用 subagent 查询、等待或续问；历史不会授予权限。"
        : "管理当前会话的只读子任务：spawn 立即返回 taskId；list 查询进度；wait 最多等30秒；send 补充资料或在已结束子会话继续；cancel 请求取消，wait 查询真实结算。profile 仅 spec/field/evidence。子结论由你汇总，不能冒充已改草稿。", params);
  }
  public ToolSchema schema() { return schema; }
  public boolean isAvailable(ToolExecutionContext context) { return scope.isMain() && context != null; }
  public void validateArguments(JsonNode args) {
    Set<String> allowed = fork ? Set.of("profile", "task") : Set.of("action", "profile", "task", "taskId", "waitMs");
    args.fieldNames().forEachRemaining(k -> { if (!allowed.contains(k)) throw new IllegalArgumentException("不支持的子任务参数"); });
    String action = fork ? "spawn" : args.path("action").asText();
    if (!List.of("spawn", "list", "wait", "send", "cancel").contains(action)) throw new IllegalArgumentException("无效 action");
    if ("spawn".equals(action) && SubagentProfile.byId(args.path("profile").asText()).isEmpty()) throw new IllegalArgumentException("需要有效 profile");
    if (List.of("spawn", "send").contains(action)) {
      JsonNode task = args.path("task");
      if (!task.isTextual() || task.asText().isBlank() || task.asText().length() > 2000) throw new IllegalArgumentException("task 需为1-2000字");
    }
    if (List.of("wait", "send", "cancel").contains(action)) {
      try { UUID.fromString(args.path("taskId").asText()); } catch (IllegalArgumentException e) { throw new IllegalArgumentException("需要真实 taskId"); }
    }
    if (args.has("waitMs") && (!args.get("waitMs").isIntegralNumber() || !args.get("waitMs").canConvertToInt()
        || args.get("waitMs").asInt() < 0 || args.get("waitMs").asInt() > 30000)) throw new IllegalArgumentException("waitMs 需为0-30000");
  }
  public CompletionStage<ToolExecutionResult> execute(String callId, JsonNode args, ToolExecutionContext context, CancellationToken token) {
    try {
      if (!owner.equals(context.userId()) || !parent.sessionId().equals(context.sessionId())) throw new IllegalArgumentException("会话身份不匹配");
      var position = new ManagedSubagentTasks.ToolPosition(context.turn(), context.step());
      String action = fork ? "spawn" : args.path("action").asText();
      String id = args.path("taskId").asText();
      Object result = switch (action) {
        case "spawn" -> tasks.spawn(parent, owner, snapshot, scope, SubagentProfile.byId(args.path("profile").asText()).orElseThrow(),
            args.path("task").asText(), fork ? seed : null, budget, parentCancellation, position);
        case "list" -> tasks.list(parent, owner, snapshot, scope, position);
        case "wait" -> tasks.waitFor(parent, owner, snapshot, scope, id, args.path("waitMs").asLong(10000), token, position);
        case "send" -> tasks.send(parent, owner, snapshot, scope, id, args.path("task").asText(), budget, parentCancellation, position);
        case "cancel" -> tasks.cancel(parent, owner, snapshot, scope, id, position);
        default -> throw new IllegalArgumentException("无效 action");
      };
      return CompletableFuture.completedFuture(ToolExecutionResult.success(List.of(new TextBlock(mapper.writeValueAsString(result)))));
    } catch (IllegalArgumentException | IllegalStateException failure) {
      return CompletableFuture.completedFuture(ToolExecutionResult.failure("SUBAGENT_REQUEST_REJECTED", "SUBAGENT_REQUEST_REJECTED: " + failure.getMessage()));
    } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
      return CompletableFuture.completedFuture(ToolExecutionResult.failure("SUBAGENT_RESULT_FAILED", "子任务已接收，但结果序列化失败；请 list 核实，不要重复派发"));
    }
  }
}
