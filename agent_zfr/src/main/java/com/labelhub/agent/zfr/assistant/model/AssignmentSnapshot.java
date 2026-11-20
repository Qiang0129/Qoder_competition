package com.labelhub.agent.zfr.assistant.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Objects;

/**
 * 工具可安全读取的作业快照。
 *
 * 所有字段在构造时规范化：字段定义统一为数组，答案统一为对象，
 * 避免每个工具各自判断输入结构。
 */
public record AssignmentSnapshot(
    String assignmentId,
    String taskId,
    String taskTitle,
    String itemId,
    String mediaType,
    String status,
    boolean editable,
    JsonNode rawPayload,
    ArrayNode fields,
    JsonNode draftAnswer,
    JsonNode latestAnswer,
    String assistantMode,
    JsonNode rework
) {

  private static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  public AssignmentSnapshot {
    Objects.requireNonNull(assignmentId, "assignmentId");
    Objects.requireNonNull(taskId, "taskId");
    Objects.requireNonNull(itemId, "itemId");
    Objects.requireNonNull(rawPayload, "rawPayload");
    Objects.requireNonNull(fields, "fields");
    Objects.requireNonNull(draftAnswer, "draftAnswer");
    Objects.requireNonNull(latestAnswer, "latestAnswer");
    assistantMode = "review".equals(assistantMode) ? "review" : "basic";
    rework = "returned".equals(status) ? objectOrEmpty(rework) : NODES.objectNode();
  }

  public static AssignmentSnapshot from(AssistantChatRequest request) {
    Objects.requireNonNull(request, "request");

    return new AssignmentSnapshot(
        text(request.assignmentId()),
        text(request.taskId()),
        blankToDefault(request.taskTitle(), "标注任务"),
        text(request.itemId()),
        blankToDefault(request.mediaType(), "text"),
        text(request.status()),
        request.editable(),
        objectOrEmpty(request.rawPayload()),
        fieldsOf(request.fields()),
        answersOf(request.draftAnswer()),
        answersOf(request.latestAnswer()),
        request.assistantMode(),
        request.rework()
    );
  }

  /** 是否已经存在草稿答案。 */
  public boolean hasDraft() {
    return draftAnswer.size() > 0;
  }

  /** 是否带有上一版提交答案。 */
  public boolean hasLatestAnswer() {
    return latestAnswer.size() > 0;
  }

  /**
   * 脱敏后的原题数据：媒体地址只保留占位符，避免把可访问地址带进模型上下文。
   */
  public ObjectNode maskedRawPayload() {
    ObjectNode copy = objectOrEmpty(rawPayload);

    if (!copy.has("media_type")) {
      copy.put("media_type", mediaType);
    }
    if (copy.hasNonNull("media_url")) {
      copy.put("media_url", "[masked media url]");
    }

    return copy;
  }

  private static String text(String value) {
    return value == null ? "" : value.trim();
  }

  private static String blankToDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value.trim();
  }

  private static ObjectNode objectOrEmpty(JsonNode node) {
    if (node == null || node.isNull()) {
      return NODES.objectNode();
    }
    if (node.isObject()) {
      return ((ObjectNode) node).deepCopy();
    }
    return NODES.objectNode();
  }

  private static ArrayNode fieldsOf(JsonNode node) {
    if (node == null || node.isNull()) {
      return NODES.arrayNode();
    }
    if (node.isArray()) {
      return ((ArrayNode) node).deepCopy();
    }
    JsonNode nested = node.path("fields");
    if (nested.isArray()) {
      return ((ArrayNode) nested).deepCopy();
    }
    return NODES.arrayNode();
  }

  /** 兼容 {answerJson:{...}} 形式的答案包装。 */
  private static ObjectNode answersOf(JsonNode node) {
    if (node == null || node.isNull()) {
      return NODES.objectNode();
    }
    if (node.isObject()) {
      JsonNode nested = node.path("answerJson");
      if (nested.isObject()) {
        return ((ObjectNode) nested).deepCopy();
      }
      return ((ObjectNode) node).deepCopy();
    }
    return NODES.objectNode();
  }
}
