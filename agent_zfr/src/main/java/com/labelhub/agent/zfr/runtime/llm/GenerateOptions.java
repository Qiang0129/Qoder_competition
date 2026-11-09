package com.labelhub.agent.zfr.runtime.llm;

import java.util.List;
import java.util.Objects;

/**
 * 一次模型请求的数据。
 *
 * @param provider        模型提供方路由，决定使用哪个适配器
 * @param model           模型名称
 * @param reasoningEffort 思考强度，不指定时为 null
 * @param messages        按顺序排列的模型消息
 * @param tools           本次请求可使用的工具，无工具时传空列表
 * @param temperature     采样温度，不指定时为 null
 * @param maxTokens       最大输出 token 数，不指定时为 null
 * @param stop            停止字符串，无配置时传空列表
 * @param sessionId       所属会话 ID，独立调用时可以为 null
 */
public record GenerateOptions(
    String provider,
    String model,
    String reasoningEffort,
    List<Message> messages,
    List<ToolSchema> tools,
    Double temperature,
    Integer maxTokens,
    List<String> stop,
    String sessionId
) {

  public GenerateOptions {
    requireText(provider, "provider");
    requireText(model, "model");

    Objects.requireNonNull(messages, "messages");
    Objects.requireNonNull(tools, "tools");
    Objects.requireNonNull(stop, "stop");

    if (reasoningEffort != null) {
      requireText(reasoningEffort, "reasoningEffort");
    }

    if (sessionId != null) {
      requireText(sessionId, "sessionId");
    }

    if (maxTokens != null && maxTokens <= 0) {
      throw new IllegalArgumentException("maxTokens must be positive");
    }

    if (temperature != null && !Double.isFinite(temperature)) {
      throw new IllegalArgumentException("temperature must be finite");
    }

    messages = List.copyOf(messages);
    tools = List.copyOf(tools);
    stop = List.copyOf(stop);
  }

  private static void requireText(String value, String name) {
    Objects.requireNonNull(value, name);

    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
