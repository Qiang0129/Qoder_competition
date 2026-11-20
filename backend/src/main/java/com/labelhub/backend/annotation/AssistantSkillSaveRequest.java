package com.labelhub.backend.annotation;

/**
 * 保存一条个人规范的请求。
 *
 * assignmentId 与 sessionKey 只用于校验归属和写审计：规范是标注员级别的，
 * 但草稿总是产生于某次作业对话，保留来源便于追溯。
 */
public record AssistantSkillSaveRequest(
    long assignmentId,
    String sessionKey,
    String name,
    String description,
    String whenToUse,
    String content,
    String baseVersion
) {}