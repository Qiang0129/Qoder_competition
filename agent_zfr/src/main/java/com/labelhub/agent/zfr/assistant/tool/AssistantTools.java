package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.validation.AssistantAnswerValidator;
import com.labelhub.agent.zfr.runtime.IToolRuntimePort;
import com.labelhub.agent.zfr.runtime.tool.DefaultToolRuntime;
import com.labelhub.agent.zfr.runtime.tool.InMemoryToolRegistry;
import com.labelhub.agent.zfr.runtime.tool.RuntimeTool;
import java.util.List;
import java.util.Objects;

/**
 * 按单次请求组装工具集。
 *
 * 工具实例绑定当前作业快照，因此不同请求之间不共享状态。
 */
public final class AssistantTools {

  private AssistantTools() {}

  public static IToolRuntimePort createRuntime(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantAnswerValidator validator
  ) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(objectMapper, "objectMapper");
    Objects.requireNonNull(validator, "validator");

    List<RuntimeTool> tools = List.of(
        new GetAssignmentBriefTool(snapshot, objectMapper),
        new GetItemContentTool(snapshot, objectMapper),
        new GetFormSchemaTool(snapshot, objectMapper),
        new GetCurrentDraftTool(snapshot, objectMapper),
        new ValidateDraftAnswerTool(snapshot, objectMapper, validator)
    );

    return new DefaultToolRuntime(new InMemoryToolRegistry(tools), objectMapper);
  }
}
