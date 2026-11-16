package com.labelhub.agent.zfr.assistant.patch;

/**
 * 把结构化字段建议推送到前端。
 *
 * 推送失败只影响卡片展示，不影响工具结果：模型仍会拿到「已提交建议」的结论，
 * 由标注员决定是否重新提问。
 */
@FunctionalInterface
public interface AssistantPatchBridge {
  void propose(AssistantPatchProposal proposal);
}
