package com.labelhub.backend.annotation;

/**
 * 一条历史事件的原文。
 *
 * payload 是事件日志里的原始 JSON，由 agent 侧决定如何截断展示；
 * 这里不做投影，避免二次读取时丢掉工具参数等细节。
 */
public record AssistantHistoryEventResponse(
    String sessionKey,
    long seq,
    String eventType,
    String createdAt,
    String payload) {}
