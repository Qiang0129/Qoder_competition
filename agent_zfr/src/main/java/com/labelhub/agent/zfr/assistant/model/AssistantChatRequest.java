package com.labelhub.agent.zfr.assistant.model;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;

/**
 * backend 代理转发给本服务的单轮助手请求。
 *
 * backend 已经在自己的事务里完成 labeler 身份、任务状态与可编辑性校验，
 * 这里只使用经 backend 校验的快照；主循环每次请求前经一次性握手刷新，不持有 labeler token。
 */
public record AssistantChatRequest(
    String assignmentId,
    String taskId,
    String taskTitle,
    String itemId,
    String mediaType,
    String status,
    boolean editable,
    String labelerId,
    /** 会话标识，由 backend 校验标注员归属，跨作业复用；为空时本次调用不落盘。 */
    String sessionKey,
    String question,
    List<HistoryItem> history,
    JsonNode rawPayload,
    JsonNode fields,
    JsonNode draftAnswer,
    JsonNode latestAnswer,
    /**
     * backend 授予本轮的工具能力：read / interact / propose / history。
     * 为空时按「只读 + 主动提问」处理，保证旧版 backend 仍可对话。
     */
    List<String> permissions,
    String assistantMode,
    JsonNode rework
) {
  public AssistantChatRequest(String assignmentId, String taskId, String taskTitle, String itemId,
      String mediaType, String status, boolean editable, String labelerId, String sessionKey,
      String question, List<HistoryItem> history, JsonNode rawPayload, JsonNode fields,
      JsonNode draftAnswer, JsonNode latestAnswer, List<String> permissions) {
    this(assignmentId, taskId, taskTitle, itemId, mediaType, status, editable, labelerId, sessionKey,
        question, history, rawPayload, fields, draftAnswer, latestAnswer, permissions, "basic", null);
  }


  /** 前端会话历史中的一条消息。 */
  public record HistoryItem(String role, String content) {}
}
