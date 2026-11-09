package com.labelhub.agent.zfr.runtime;

import java.util.List;
import java.util.Objects;

/**
 * Loop 使用的模型配置和执行限制。
 */
public record ReactLoopOptions(
    String provider,
    String model,
    String reasoningEffort,
    Double temperature,
    Integer maxTokens,
    List<String> stop,
    int maxSteps
) {

  public ReactLoopOptions {
    requireText(provider, "provider");
    requireText(model, "model");

    if (reasoningEffort != null) {
      requireText(reasoningEffort, "reasoningEffort");
    }

    if (temperature != null && !Double.isFinite(temperature)) {
      throw new IllegalArgumentException("temperature must be finite");
    }

    if (maxTokens != null && maxTokens <= 0) {
      throw new IllegalArgumentException("maxTokens must be positive");
    }

    if (maxSteps <= 0) {
      throw new IllegalArgumentException("maxSteps must be positive");
    }

    stop = List.copyOf(Objects.requireNonNull(stop, "stop"));
  }

  private static void requireText(String value, String name) {
    Objects.requireNonNull(value, name);

    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
