package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;

/**
 * 作业概览：任务信息、状态与可用数据规模。
 * 模型通常先用它确认当前在标注什么、能改什么。
 */
public final class GetAssignmentBriefTool extends AbstractSnapshotTool {

  public static final String NAME = "get_assignment_brief";

  public GetAssignmentBriefTool(AssignmentSnapshot snapshot, ObjectMapper objectMapper) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "读取当前作业的概览：任务标题、题目 ID、媒体类型、作业状态、是否可编辑、字段数量、是否已有草稿。"
            + "在回答任何与当前题目有关的问题前先调用它。",
        emptyParameters(objectMapper)
    );
  }

  @Override
  public boolean isConcurrencySafe(JsonNode arguments) { return true; }

  @Override
  protected String render(JsonNode arguments) {
    ObjectNode result = objectMapper.createObjectNode();
    result.put("assignmentId", snapshot.assignmentId());
    result.put("taskId", snapshot.taskId());
    result.put("taskTitle", snapshot.taskTitle());
    result.put("itemId", snapshot.itemId());
    result.put("mediaType", snapshot.mediaType());
    result.put("status", snapshot.status());
    result.put("editable", snapshot.editable());
    result.put("assistantMode", snapshot.assistantMode());
    result.put("hasReworkFeedback", snapshot.rework().path("returned").asBoolean(false));
    result.put("fieldCount", snapshot.fields().size());
    result.put("hasDraft", snapshot.hasDraft());
    result.put("hasLatestAnswer", snapshot.hasLatestAnswer());

    if (!snapshot.editable()) {
      result.put("warning", "当前作业不可编辑，只能给出理解性建议，不能建议直接提交。");
    }

    return toJson(result);
  }
}
