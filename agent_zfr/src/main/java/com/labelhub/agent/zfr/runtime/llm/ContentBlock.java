package com.labelhub.agent.zfr.runtime.llm;

/**
 * 一条消息中的一个内容块。
 */
public sealed interface ContentBlock
    permits TextBlock, ReasoningBlock, ToolCallBlock {

  String type();
}
