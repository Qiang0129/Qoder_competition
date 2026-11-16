package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.interaction.AssistantInteractionRegistry;
import com.labelhub.agent.zfr.assistant.interaction.AssistantUiBridge;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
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
      long askUserTimeoutMs
  ) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(objectMapper, "objectMapper");
    Objects.requireNonNull(validator, "validator");
    Objects.requireNonNull(skillCatalog, "skillCatalog");
    Objects.requireNonNull(interactions, "interactions");

    List<RuntimeTool> tools = new ArrayList<>(List.of(
        new GetAssignmentBriefTool(snapshot, objectMapper),
        new GetItemContentTool(snapshot, objectMapper),
        new GetFormSchemaTool(snapshot, objectMapper),
        new GetCurrentDraftTool(snapshot, objectMapper),
        new ValidateDraftAnswerTool(snapshot, objectMapper, validator),
        new AskUserQuestionTool(objectMapper, interactions, uiBridge, askUserTimeoutMs)
    ));

    // 没有配置任何规范时不注册 load_skill，避免模型对着空目录反复试错。
    if (!skillCatalog.list().isEmpty()) {
      tools.add(new LoadSkillTool(snapshot, objectMapper, skillCatalog));
    }

    return new DefaultToolRuntime(new InMemoryToolRegistry(tools), objectMapper);
  }
}
