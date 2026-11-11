package com.labelhub.backend.annotation;

import java.util.List;

/**
 * 标注助手会话视图。
 *
 * 会话按标注员维度共享：切换作业不会切换会话，前端刷新后用同一个
 * sessionKey 继续提问即可接上历史；messages 是模型可见历史的投影，
 * 不包含工具调用与推理内容。
 */
public record AssistantConversationResponse(
    String sessionKey,
    String title,
    String status,
    String lastMessagePreview,
    String updatedAt,
    List<Message> messages) {

  public AssistantConversationResponse {
    messages = messages == null ? List.of() : List.copyOf(messages);
  }

  /** 一条用户可见消息；createdAt 为 ISO-8601 本地时间。 */
  public record Message(String role, String content, String createdAt) {}
}
