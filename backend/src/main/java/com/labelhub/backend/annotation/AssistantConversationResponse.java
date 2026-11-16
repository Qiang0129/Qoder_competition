package com.labelhub.backend.annotation;

import java.util.List;

/**
 * 标注助手会话视图。
 *
 * 会话按标注员维度共享：切换作业不会切换会话，前端刷新后用同一个
 * sessionKey 继续提问即可接上历史；messages 是模型可见历史的投影，
 * 包含用户、助手消息以及工具调用事件（role = tool）。
 *
 * 工具事件保留 callId：同一次调用的 tool/call 与 tool/result
 * 由前端按 callId 合并成一张卡片，历史与实时流因此得到同一套渲染。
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

  /**
   * 一条用户可见消息。
   *
   * @param role     user / assistant / tool
   * @param content  消息正文；工具事件里是参数或结果摘要
   * @param callId   工具调用 ID，仅 tool 行有值
   * @param toolName 工具名称，仅 tool 行有值
   * @param isError  工具调用是否失败，仅 tool 行有意义
   */
  public record Message(
      String role,
      String content,
      String createdAt,
      String callId,
      String toolName,
      boolean isError) {}
}
