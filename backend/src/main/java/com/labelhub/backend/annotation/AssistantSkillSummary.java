package com.labelhub.backend.annotation;

/**
 * 标注规范目录项。
 *
 * 只包含名称与说明：正文由 agent 的 load_skill 按需加载，
 * 避免把全部规范一次性塞进模型上下文。
 */
public record AssistantSkillSummary(
    String name,
    String description,
    String whenToUse
) {}
