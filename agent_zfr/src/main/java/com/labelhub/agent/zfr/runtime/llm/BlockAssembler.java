package com.labelhub.agent.zfr.runtime.llm;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 将一次模型调用的流式分片组装为内容块。
 * 每次模型调用创建一个实例。
 */
public final class BlockAssembler {

  /** LinkedHashMap 保留内容块首次出现的顺序。 */
  private final Map<Integer, PartialBlock> partials = new LinkedHashMap<>();

  private TokenUsage usage;

  private FinishReason finish;

  /** 接收一个流式分片。 */
  public synchronized void push(StreamChunk chunk) {
    Objects.requireNonNull(chunk, "chunk");

    if (finish != null) {
      throw new IllegalStateException("Cannot accept chunks after finish");
    }

    if (chunk instanceof StreamChunk.BlockStart start) {
      ensure(start.index(), start.blockType());
      return;
    }

    if (chunk instanceof StreamChunk.TextDelta delta) {
      PartialBlock partial = ensure(delta.index(), "text");

      if (partial.block == null) {
        partial.text.append(delta.text());
      }

      return;
    }

    if (chunk instanceof StreamChunk.ReasoningDelta delta) {
      PartialBlock partial = ensure(delta.index(), "reasoning");

      if (partial.block == null) {
        partial.text.append(delta.text());
      }

      return;
    }

    if (chunk instanceof StreamChunk.ToolCallDelta delta) {
      PartialBlock partial = ensure(delta.index(), "tool-call");

      if (partial.block == null) {
        partial.toolCallId = delta.id();

        if (delta.name() != null) {
          partial.toolCallName = delta.name();
        }

        partial.arguments.append(delta.argumentsDelta());
      }

      return;
    }

    if (chunk instanceof StreamChunk.BlockEnd end) {
      PartialBlock partial = ensure(end.index(), end.block().type());

      // 第一次结束时的完整内容作为最终结果。
      if (partial.block == null) {
        partial.block = end.block();
        partial.text.setLength(0);
        partial.arguments.setLength(0);
      }

      return;
    }

    if (chunk instanceof StreamChunk.Usage reported) {
      usage = reported.usage();
      return;
    }

    if (chunk instanceof StreamChunk.Finish ended) {
      finish = ended.reason();
      return;
    }

    throw new IllegalArgumentException("Unsupported chunk: " + chunk.type());
  }

  /**
   * 获取完整内容块，没有 BlockEnd 时根据已经收到的增量组装。
   * 达到输出上限时，丢弃工具调用。
   */
  public synchronized List<ContentBlock> blocks() {
    List<ContentBlock> result = new ArrayList<>();

    for (PartialBlock partial : partials.values()) {
      if (finish instanceof FinishReason.MaxTokens
          && "tool-call".equals(typeOf(partial))) {
        continue;
      }

      result.add(assemble(partial));
    }

    return List.copyOf(result);
  }

  /**
   * 获取取消时可以保留的输出。
   * 只保留非空白文本和思考内容，不保留工具调用。
   */
  public synchronized List<ContentBlock> interruptedBlocks() {
    List<ContentBlock> result = new ArrayList<>();

    for (PartialBlock partial : partials.values()) {
      String type = typeOf(partial);

      if (!"text".equals(type) && !"reasoning".equals(type)) {
        continue;
      }

      ContentBlock block = assemble(partial);

      if (block instanceof TextBlock text && !text.text().isBlank()) {
        result.add(block);
      } else if (block instanceof ReasoningBlock reasoning && !reasoning.text().isBlank()) {
        result.add(block);
      }
    }

    return List.copyOf(result);
  }

  /** 模型报告的用量，未报告时返回 null。 */
  public synchronized TokenUsage usage() {
    return usage;
  }

  public synchronized boolean hasFinished() {
    return finish != null;
  }

  /** 获取已收到的结束原因。 */
  public synchronized FinishReason finish() {
    if (finish == null) {
      throw new IllegalStateException("Stream has not reported a finish reason");
    }

    return finish;
  }

  /** 构造正常输出的助手消息。 */
  public synchronized Message.Assistant message(String id, MessageSource.Model source) {
    return new Message.Assistant(id, blocks(), source);
  }

  private PartialBlock ensure(int index, String blockType) {
    return partials.computeIfAbsent(index, ignored -> new PartialBlock(blockType));
  }

  private static String typeOf(PartialBlock partial) {
    return partial.block != null ? partial.block.type() : partial.blockType;
  }

  private static ContentBlock assemble(PartialBlock partial) {
    if (partial.block != null) {
      return partial.block;
    }

    return switch (partial.blockType) {
      case "text" -> new TextBlock(partial.text.toString());
      case "reasoning" -> new ReasoningBlock(partial.text.toString());
      case "tool-call" -> {
        if (partial.toolCallId == null || partial.toolCallId.isBlank()
            || partial.toolCallName == null || partial.toolCallName.isBlank()) {
          throw new IllegalStateException("Incomplete tool call: missing id or name");
        }

        yield new ToolCallBlock(
            partial.toolCallId,
            partial.toolCallName,
            partial.arguments.toString()
        );
      }
      default -> throw new IllegalStateException(
          "Cannot assemble block type: " + partial.blockType
      );
    };
  }

  /** 一个内容块尚在接收中的状态。 */
  private static final class PartialBlock {

    private final String blockType;

    private final StringBuilder text = new StringBuilder();

    private final StringBuilder arguments = new StringBuilder();

    private String toolCallId;

    private String toolCallName;

    /** 非 null 表示已经收到完整块。 */
    private ContentBlock block;

    private PartialBlock(String blockType) {
      this.blockType = blockType;
    }
  }
}
