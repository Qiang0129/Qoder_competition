package com.labelhub.agent.zfr.runtime.llm;

import java.util.Objects;

/**
 * 模型提出的一次工具调用。
 *
 * @param id        工具调用 ID，用于关联工具结果
 * @param name      工具名称
 * @param arguments 模型生成的原始 JSON 参数字符串
 */
public record ToolCallBlock(
    String id,
    String name,
    String arguments
) implements ContentBlock {

  public ToolCallBlock {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(arguments, "arguments");

    if (id.isBlank()) {
      throw new IllegalArgumentException("id must not be blank");
    }
    if (name.isBlank()) {
      throw new IllegalArgumentException("name must not be blank");
    }
  }

  @Override
  public String type() {
    return "tool-call";
  }
}
