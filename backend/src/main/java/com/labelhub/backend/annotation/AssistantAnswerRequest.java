package com.labelhub.backend.annotation;

import java.util.List;

/**
 * 标注员对 AI 主动提问的回答。
 *
 * 前端把卡片上的选择提交到这里，backend 校验会话归属后转发给 agent_zfr，
 * 由它在内存里唤醒正在等待的工具。requestId 由 agent 生成且一次性有效。
 */
public record AssistantAnswerRequest(
    String sessionKey,
    String requestId,
    List<Answer> answers,
    Boolean skipped) {

  /** 单个问题的回答：选中项 + 可选自由输入。 */
  public record Answer(String questionId, List<String> selected, String freeText) {}
}