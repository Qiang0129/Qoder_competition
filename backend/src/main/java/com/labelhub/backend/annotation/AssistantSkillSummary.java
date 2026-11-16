package com.labelhub.backend.annotation;

/**
 * 标注规范目录项。
 *
 * 只包含名称与说明：正文由 agent 按需读取，避免把全部规范一次性塞进模型上下文。
 * source 用于区分团队规范（builtin）与标注员自己保存的规范（mine）。
 */
public record AssistantSkillSummary(
    String name,
    String description,
    String whenToUse,
    String source
) {}