package com.labelhub.agent.zfr.assistant.api;

/**
 * 运行中补充指令。
 *
 * 由 backend 校验会话归属与标注员身份后转发；agent_zfr 只负责排队，
 * 不解释这条指令，也不打断已经发出的模型请求。
 */
public record AssistantSteerRequest(
    String sessionKey,
    String labelerId,
    String message
) {
}
