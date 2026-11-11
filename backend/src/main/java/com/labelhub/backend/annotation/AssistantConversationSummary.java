package com.labelhub.backend.annotation;

/**
 * 会话列表中的一条摘要。
 *
 * 只包含列表页需要的字段；打开会话时再单独拉取消息，
 * 避免一次返回全部历史把响应撑大。
 */
public record AssistantConversationSummary(
    String sessionKey,
    String title,
    String lastMessagePreview,
    String status,
    int turnCount,
    String updatedAt) {}
