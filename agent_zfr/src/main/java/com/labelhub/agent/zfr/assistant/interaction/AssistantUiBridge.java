package com.labelhub.agent.zfr.assistant.interaction;

import java.util.List;

/**
 * 工具执行期间向 SSE 订阅者推送交互事件的回调。
 *
 * 工具本身不持有网络写出能力：主动提问需要前端立刻看到问题卡片，
 * 因此由本轮请求把「如何推送」注入进来，工具只负责声明要问什么。
 * 实现方必须吞掉异常，不能因为前端断开就让工具执行失败。
 */
@FunctionalInterface
public interface AssistantUiBridge {

  /** 未接入推送时的空实现，工具退化为直接超时。 */
  AssistantUiBridge NONE = (callId, requestId, questions) -> {
  };

  /**
   * 模型提出了一个需要标注员回答的问题。
   *
   * @param callId    触发本次提问的工具调用 ID，工具结束时前端据此关闭卡片
   * @param requestId 本次提问的请求 ID，答案按它回传
   * @param questions 问题列表，顺序即展示顺序
   */
  void questionAsked(String callId, String requestId, List<AssistantQuestion> questions);
}