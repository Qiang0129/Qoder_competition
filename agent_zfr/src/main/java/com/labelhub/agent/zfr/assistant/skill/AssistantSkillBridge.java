package com.labelhub.agent.zfr.assistant.skill;

/**
 * 向 SSE 订阅者推送规范草稿的回调。
 *
 * 与字段建议的桥接约定一致：实现方必须吞掉异常，
 * 推送失败只影响卡片展示，不应让本轮回答失败。
 */
@FunctionalInterface
public interface AssistantSkillBridge {

  /** 未接入推送时的空实现，工具退化为只返回文本说明。 */
  AssistantSkillBridge NONE = proposal -> {
  };

  void propose(AssistantSkillProposal proposal);
}