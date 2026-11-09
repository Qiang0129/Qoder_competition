package com.labelhub.agent.zfr.runtime.llm;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/**
 * 提供给模型的工具定义。
 *
 * @param name        工具名称
 * @param description 工具用途说明
 * @param parameters  参数的 JSON Schema 对象
 */
public record ToolSchema(
    String name,
    String description,
    JsonNode parameters
) {

  public ToolSchema {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(description, "description");
    Objects.requireNonNull(parameters, "parameters");

    if (name.isBlank()) {
      throw new IllegalArgumentException("name must not be blank");
    }

    if (!parameters.isObject()) {
      throw new IllegalArgumentException("parameters must be a JSON object");
    }

    // JsonNode 可能可变，保存独立副本。
    parameters = parameters.deepCopy();
  }

  /** 返回副本，避免调用方修改内部工具定义。 */
  @Override
  public JsonNode parameters() {
    return parameters.deepCopy();
  }
}
