package com.labelhub.agent.zfr.runtime.llm;

import java.util.Objects;

/**
 * 消息在系统内部的来源。
 */
public sealed interface MessageSource
    permits MessageSource.User,
            MessageSource.Model,
            MessageSource.Tool,
            MessageSource.SystemPrompt {

  String kind();

  /** 用户直接输入。 */
  record User() implements MessageSource {

    @Override
    public String kind() {
      return "user";
    }
  }

  /** 模型生成。 */
  record Model(String provider, String model) implements MessageSource {

    public Model {
      requireText(provider, "provider");
      requireText(model, "model");
    }

    @Override
    public String kind() {
      return "model";
    }
  }

  /** 工具执行产生。 */
  record Tool(String name) implements MessageSource {

    public Tool {
      requireText(name, "name");
    }

    @Override
    public String kind() {
      return "tool";
    }
  }

  /** 系统提示词构造器产生。 */
  record SystemPrompt() implements MessageSource {

    @Override
    public String kind() {
      return "system-prompt";
    }
  }

  private static void requireText(String value, String name) {
    Objects.requireNonNull(value, name);

    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
