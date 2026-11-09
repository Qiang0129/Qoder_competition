package com.labelhub.agent.zfr.runtime.llm;

import java.util.Objects;

/**
 * 模型适配器输出的流式数据。
 * index 用于关联同一个内容块的开始、增量和结束。
 */
public sealed interface StreamChunk
    permits StreamChunk.BlockStart,
            StreamChunk.TextDelta,
            StreamChunk.ReasoningDelta,
            StreamChunk.ToolCallDelta,
            StreamChunk.BlockEnd,
            StreamChunk.Usage,
            StreamChunk.Finish {

  String type();

  /**
   * 开始一个内容块。
   *
   * @param index     内容块下标，从 0 开始
   * @param blockType 当前支持 text、reasoning、tool-call
   */
  record BlockStart(int index, String blockType) implements StreamChunk {

    public BlockStart {
      requireIndex(index);
      Objects.requireNonNull(blockType, "blockType");

      if (blockType.isBlank()) {
        throw new IllegalArgumentException("blockType must not be blank");
      }
    }

    @Override
    public String type() {
      return "block-start";
    }
  }

  /** 普通文本增量。 */
  record TextDelta(int index, String text) implements StreamChunk {

    public TextDelta {
      requireIndex(index);
      Objects.requireNonNull(text, "text");
    }

    @Override
    public String type() {
      return "text-delta";
    }
  }

  /** 思考内容增量。 */
  record ReasoningDelta(int index, String text) implements StreamChunk {

    public ReasoningDelta {
      requireIndex(index);
      Objects.requireNonNull(text, "text");
    }

    @Override
    public String type() {
      return "reasoning-delta";
    }
  }

  /**
   * 工具调用参数增量。
   *
   * @param id             工具调用 ID
   * @param name           工具名称，本分片未提供时为 null
   * @param argumentsDelta 参数字符串的新增部分
   */
  record ToolCallDelta(
      int index,
      String id,
      String name,
      String argumentsDelta
  ) implements StreamChunk {

    public ToolCallDelta {
      requireIndex(index);
      Objects.requireNonNull(id, "id");
      Objects.requireNonNull(argumentsDelta, "argumentsDelta");

      if (id.isBlank()) {
        throw new IllegalArgumentException("id must not be blank");
      }
    }

    @Override
    public String type() {
      return "tool-call-delta";
    }
  }

  /** 一个内容块结束，携带组装完整的内容块。 */
  record BlockEnd(int index, ContentBlock block) implements StreamChunk {

    public BlockEnd {
      requireIndex(index);
      Objects.requireNonNull(block, "block");
    }

    @Override
    public String type() {
      return "block-end";
    }
  }

  /** 本次请求的 token 用量。 */
  record Usage(TokenUsage usage) implements StreamChunk {

    public Usage {
      Objects.requireNonNull(usage, "usage");
    }

    @Override
    public String type() {
      return "usage";
    }
  }

  /**
   * 本次模型生成结束。
   * 正常消费到结束的流应只有一个 Finish，之后不再输出数据块。
   */
  record Finish(FinishReason reason) implements StreamChunk {

    public Finish {
      Objects.requireNonNull(reason, "reason");
    }

    @Override
    public String type() {
      return "finish";
    }
  }

  private static void requireIndex(int index) {
    if (index < 0) {
      throw new IllegalArgumentException("index must not be negative");
    }
  }
}
