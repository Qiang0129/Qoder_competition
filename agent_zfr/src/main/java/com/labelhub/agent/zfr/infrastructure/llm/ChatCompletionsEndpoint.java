package com.labelhub.agent.zfr.infrastructure.llm;

import java.util.Objects;

/**
 * 一次请求使用的模型端点。
 *
 * @param baseUrl    服务地址，可能是 base 也可能是完整地址
 * @param useFullUrl 为 true 时 baseUrl 已是完整 chat/completions 地址
 * @param apiKey     供应商密钥
 * @param model      模型名称
 * @param wireApi    协议类型，当前只支持 chat_completions
 */
public record ChatCompletionsEndpoint(
    String baseUrl,
    boolean useFullUrl,
    String apiKey,
    String model,
    String wireApi
) {

  public static final String WIRE_API_CHAT_COMPLETIONS = "chat_completions";

  public ChatCompletionsEndpoint {
    Objects.requireNonNull(baseUrl, "baseUrl");
    Objects.requireNonNull(apiKey, "apiKey");
    Objects.requireNonNull(model, "model");

    if (baseUrl.isBlank()) {
      throw new IllegalArgumentException("baseUrl must not be blank");
    }
    if (model.isBlank()) {
      throw new IllegalArgumentException("model must not be blank");
    }
  }

  /** 解析出真正的 chat/completions 地址。 */
  public String resolveChatCompletionsUrl() {
    String base = trimTrailingSlash(baseUrl);

    if (useFullUrl) {
      if (base.endsWith("/chat/completions")) {
        return base;
      }
      if (base.endsWith("/responses")) {
        return base.substring(0, base.length() - "/responses".length()) + "/chat/completions";
      }
      return base + "/chat/completions";
    }

    return base + "/chat/completions";
  }

  private static String trimTrailingSlash(String value) {
    String result = value.trim();

    while (result.endsWith("/") && result.length() > "https://".length()) {
      result = result.substring(0, result.length() - 1);
    }

    return result;
  }
}
