package com.labelhub.agent.zfr.assistant.model;

import java.util.Objects;

/**
 * 一次助手请求实际使用的模型配置。
 *
 * 正常情况下来自 backend 的运行时配置；backend 不可用时退回到本地环境变量。
 *
 * `wireApi` 只记录 backend 声明的协议名（其配置域固定为 responses），
 * ReAct 链路固定使用 Chat Completions，不据此选择协议。
 */
public record ModelRuntimeConfig(
    String apiBaseUrl,
    boolean useFullUrl,
    String apiKey,
    String modelName,
    String reasoningEffort,
    String wireApi
) {

  public ModelRuntimeConfig {
    Objects.requireNonNull(apiBaseUrl, "apiBaseUrl");
    Objects.requireNonNull(apiKey, "apiKey");
    Objects.requireNonNull(modelName, "modelName");

    if (apiBaseUrl.isBlank()) {
      throw new IllegalArgumentException("apiBaseUrl must not be blank");
    }
    if (modelName.isBlank()) {
      throw new IllegalArgumentException("modelName must not be blank");
    }
  }

  /** 推理强度为空时不下发该字段，保留服务端默认值。 */
  public String reasoningEffortOrNull() {
    return reasoningEffort == null || reasoningEffort.isBlank() ? null : reasoningEffort;
  }
}
