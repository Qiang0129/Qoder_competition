package com.labelhub.agent.zfr.runtime.context;

import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.ReasoningBlock;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import java.util.List;

/**
 * 估算一次请求占用的 token。
 *
 * 这里使用启发式估算而不是分词器：标注助手主要用于判断是否需要压缩，
 * 不需要与具体供应商的计数完全一致，因此宁可高估，避免请求被服务端拒绝。
 */
public final class TokenEstimator {

  /** 中文约 1 字 ≈ 1 token，英文约 4 字符 ≈ 1 token，取 3 作为折中分母。 */
  private static final int CHARS_PER_TOKEN = 3;

  /** 每条消息的协议开销。 */
  private static final int MESSAGE_OVERHEAD = 4;

  /** 每个工具定义的基础开销。 */
  private static final int TOOL_OVERHEAD = 12;

  public int estimate(List<Message> messages, List<ToolSchema> tools) {
    long tokens = 0;

    for (Message message : messages) {
      tokens += MESSAGE_OVERHEAD;
      tokens += contentTokens(message.content());
    }

    for (ToolSchema tool : tools) {
      tokens += TOOL_OVERHEAD;
      tokens += tool.name().length() / CHARS_PER_TOKEN;
      tokens += tool.description().length() / CHARS_PER_TOKEN;
      tokens += tool.parameters().toString().length() / CHARS_PER_TOKEN;
    }

    return (int) Math.min(Integer.MAX_VALUE, tokens);
  }

  /** 只估算一段正文；工具结果大小策略用它判断是否需要缩略。 */
  public int estimateContent(List<ContentBlock> content) {
    return (int) Math.min(Integer.MAX_VALUE, contentTokens(content));
  }

  private long contentTokens(List<ContentBlock> content) {
    long tokens = 0;

    for (ContentBlock block : content) {
      if (block instanceof TextBlock text) {
        tokens += text.text().length() / CHARS_PER_TOKEN;
      } else if (block instanceof ReasoningBlock reasoning) {
        tokens += reasoning.text().length() / CHARS_PER_TOKEN;
      } else if (block instanceof ToolCallBlock call) {
        tokens += (call.name().length() + call.arguments().length()) / CHARS_PER_TOKEN;
      }
    }

    return tokens;
  }
}
