package com.labelhub.agent.zfr.runtime;

import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;

/** 本轮执行的实时视图；完整消息与工具结果仍以 SessionLog 为准。实现不得抛出异常。 */
public interface ReactLoopListener {

  ReactLoopListener NONE = new ReactLoopListener() {};

  default void onUser(long turn, Message.User message) {
  }

  default void onChunk(long turn, long step, StreamChunk chunk) {
  }

  default void onAssistant(long turn, long step, Message.Assistant message) {
  }

  default void onToolStarted(long turn, long step, ToolCallBlock call) {
  }

  default void onToolResult(long turn, long step, ToolCallBlock call, ToolExecutionResult result) {
  }
}
