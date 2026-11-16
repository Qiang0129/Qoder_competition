package com.labelhub.agent.zfr.assistant.api;

import java.util.List;

/**
 * 标注员对主动提问的回答。
 *
 * 由 backend 校验会话归属后转发，agent_zfr 只按 requestId 唤醒等待中的工具；
 * 请求 ID 是一次性的，回答成功后再提交会被拒绝。
 */
public record AssistantAnswerRequest(
    String sessionKey,
    String requestId,
    List<Answer> answers,
    Boolean skipped
) {

  /** 单个问题的回答：选项 + 可选自由输入。 */
  public record Answer(String questionId, List<String> selected, String freeText) {}
}