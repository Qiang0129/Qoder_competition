package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.history.AssistantHistoryClient;
import com.labelhub.agent.zfr.assistant.interaction.AssistantInteractionRegistry;
import com.labelhub.agent.zfr.assistant.interaction.AssistantUiBridge;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.patch.AssistantPatchBridge;
import com.labelhub.agent.zfr.assistant.permission.AssistantToolScope;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillBridge;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.validation.AssistantAnswerValidator;
import com.labelhub.agent.zfr.runtime.IToolRuntimePort;
import com.labelhub.agent.zfr.runtime.tool.DefaultToolRuntime;
import com.labelhub.agent.zfr.runtime.tool.InMemoryToolRegistry;
import com.labelhub.agent.zfr.runtime.tool.RuntimeTool;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * 按单次请求组装工具集。
 *
 * 工具实例绑定当前作业快照，因此不同请求之间不共享状态；
 * 主动提问工具还绑定本轮的 SSE 推送能力与待答注册表。
 *
 * 注册由 {@link AssistantToolScope} 统一把关：权限允许且工具名在名单内才会注册，
 * 运行层执行前还会再检查一次。子 Agent 的作用域从主助手收窄而来，
 * 因此这里即便传入写入类工具也不会被子 Agent 拿到。
 *
 * 写入类能力（字段建议、规范草稿）只产出结构化 proposal，真正落盘必须由标注员
 * 在前端确认；历史检索与建议能力都由 backend 下发的权限决定是否注册。
 */
public final class AssistantTools {

  private AssistantTools() {}

  public static IToolRuntimePort createRuntime(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantAnswerValidator validator,
      AssistantSkillCatalog skillCatalog,
      AssistantInteractionRegistry interactions,
      AssistantUiBridge uiBridge,
      long askUserTimeoutMs,
      AssistantToolScope scope,
      AssistantPatchBridge patchBridge,
      AssistantSkillBridge skillBridge,
      AssistantHistoryClient historyClient,
      String labelerId,
      String excludeSessionKey
  ) {
    return createRuntime(
        snapshot, objectMapper, validator, skillCatalog, interactions, uiBridge,
        askUserTimeoutMs, scope, patchBridge, skillBridge, historyClient,
        labelerId, excludeSessionKey, List.of());
  }

  /**
   * 组装工具集，并追加调用方自带的一次性工具。
   *
   * extras 同样要过作用域检查：子 Agent 通过它注册 submit_findings，
   * 但这不会成为绕过权限的入口。
   */
  public static IToolRuntimePort createRuntime(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantAnswerValidator validator,
      AssistantSkillCatalog skillCatalog,
      AssistantInteractionRegistry interactions,
      AssistantUiBridge uiBridge,
      long askUserTimeoutMs,
      AssistantToolScope scope,
      AssistantPatchBridge patchBridge,
      AssistantSkillBridge skillBridge,
      AssistantHistoryClient historyClient,
      String labelerId,
      String excludeSessionKey,
      List<RuntimeTool> extraTools
  ) {
    return createRuntime(snapshot, objectMapper, validator, skillCatalog, interactions, uiBridge,
        askUserTimeoutMs, scope, patchBridge, skillBridge, historyClient, labelerId, excludeSessionKey,
        extraTools, AssistantRuntimePlugins.DEFAULTS);
  }

  public static IToolRuntimePort createRuntime(
      AssignmentSnapshot snapshot, ObjectMapper objectMapper, AssistantAnswerValidator validator,
      AssistantSkillCatalog skillCatalog, AssistantInteractionRegistry interactions, AssistantUiBridge uiBridge,
      long askUserTimeoutMs, AssistantToolScope scope, AssistantPatchBridge patchBridge,
      AssistantSkillBridge skillBridge, AssistantHistoryClient historyClient, String labelerId,
      String excludeSessionKey, List<RuntimeTool> extraTools, List<String> enabledPlugins) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(objectMapper, "objectMapper");
    Objects.requireNonNull(validator, "validator");
    Objects.requireNonNull(skillCatalog, "skillCatalog");
    Objects.requireNonNull(scope, "scope");
    Objects.requireNonNull(extraTools, "extraTools");

    // 即便内部调用方遗漏任务模式收窄，这个注册入口仍强制执行。
    scope = scope.forTaskMode(snapshot.assistantMode());
    final AssistantToolScope effectiveScope = scope;
    List<RuntimeTool> tools = new ArrayList<>();

    addIfAllowed(tools, scope, new GetAssignmentBriefTool(snapshot, objectMapper));
    if (snapshot.rework().path("returned").asBoolean(false))
      addIfAllowed(tools, scope, new GetReworkFeedbackTool(snapshot, objectMapper));
    addIfAllowed(tools, scope, new GetItemContentTool(snapshot, objectMapper));
    addIfAllowed(tools, scope, new GetFormSchemaTool(snapshot, objectMapper));
    addIfAllowed(tools, scope, new GetCurrentDraftTool(snapshot, objectMapper));
    addIfAllowed(tools, scope, new ValidateDraftAnswerTool(snapshot, objectMapper, validator));

    // 主动提问只属于主助手：子 Agent 只读复核，不应该把标注员拉进问答。
    if (scope.isMain() && interactions != null) {
      addIfAllowed(tools, scope, new AskUserQuestionTool(
          objectMapper, interactions, uiBridge, askUserTimeoutMs));
    }

    // 没有配置任何规范时不注册 load_skill，避免模型对着空目录反复试错。
    if (!skillCatalog.list(labelerId).isEmpty()) {
      addIfAllowed(tools, scope, new LoadSkillTool(snapshot, objectMapper, skillCatalog, labelerId));
      addIfAllowed(tools, scope, new ReadSkillResourceTool(snapshot, objectMapper, skillCatalog, labelerId));
    }

    // 只有作用域带有 propose 且作业可编辑时才展示字段建议工具。
    if (patchBridge != null && snapshot.editable()) {
      addIfAllowed(tools, scope,
          new ProposePatchesTool(snapshot, objectMapper, patchBridge, skillCatalog, labelerId));
    }

    // 规范草稿只能落到标注员自己的目录，且必须由标注员确认后才写盘。
    if (skillBridge != null) {
      addIfAllowed(tools, scope,
          new ProposeSkillTool(snapshot, objectMapper, skillCatalog, labelerId, skillBridge));
    }

    // 历史检索是跨会话只读能力，未授权时不注册，模型也就无从调用。
    if (historyClient != null) {
      addIfAllowed(tools, scope,
          new SearchHistoryTool(snapshot, objectMapper, historyClient, labelerId, excludeSessionKey));
      addIfAllowed(tools, scope,
          new ReadHistoryEventTool(snapshot, objectMapper, historyClient, labelerId));
    }

    for (RuntimeTool extra : extraTools) {
      if (extra != null) {
        addIfAllowed(tools, scope, extra);
      }
    }

    var identityPolicy = new com.labelhub.agent.zfr.runtime.tool.intercept.ToolExecutionInterceptor() {
      public java.util.concurrent.CompletionStage<Before> before(com.labelhub.agent.zfr.runtime.tool.intercept.ToolInvocation invocation) {
        boolean allowed = effectiveScope.allows(invocation.call().name())
            && (labelerId == null || labelerId.equals(invocation.context().userId()));
        return java.util.concurrent.CompletableFuture.completedFuture(allowed ? Before.allow() : Before.deny("工具身份或作用域不匹配"));
      }
    };
    return new AssistantRuntimePlugins(tools, enabledPlugins, objectMapper, scope, List.of(identityPolicy));
  }

  /** 注册前先过作用域：权限不足或不在名单内的工具不会出现在 schema 里。 */
  private static void addIfAllowed(
      List<RuntimeTool> tools,
      AssistantToolScope scope,
      RuntimeTool tool
  ) {
    if (scope.allows(tool.schema().name())) {
      tools.add(tool);
    }
  }
}
