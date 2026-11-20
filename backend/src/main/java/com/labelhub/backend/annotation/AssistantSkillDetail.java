package com.labelhub.backend.annotation;

/**
 * 规范详情：规范库点开后展示的全文。
 *
 * content 只用于界面预览，不会被写进对话上下文；真正让模型读到正文
 * 仍然由标注员发送 /规范名 或模型调用 load_skill 完成。
 */
public record AssistantSkillDetail(
    String name,
    String description,
    String whenToUse,
    String content,
    String source,
    String version
) {}