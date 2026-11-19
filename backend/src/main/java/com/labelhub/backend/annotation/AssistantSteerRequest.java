package com.labelhub.backend.annotation;

/**
 * 运行中补充指令。
 *
 * 只带会话键与一句话：作业快照沿用本轮已经开始的那一轮，不回传、不重算，
 * 避免补充指令把上下文换成「另一个作业」。
 */
public record AssistantSteerRequest(
    String sessionKey,
    String message
) {
}
