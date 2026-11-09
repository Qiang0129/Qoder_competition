package com.labelhub.agent.zfr.infrastructure.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.zfr.runtime.llm.TokenUsage;
import java.util.Optional;

/**
 * 将 Chat Completions 的 usage 转换为内部 token 用量。
 *
 * 内部 inputTokens 表示未缓存的输入，缓存读取单独记录。
 * 缺少必要字段时返回空，不伪造用量。
 */
public final class ChatCompletionsUsageDecoder {

  /**
   * @param usage 事件中的 usage 字段，而不是整个事件
   * @return 没有 usage 或缺少必要计数时返回空
   */
  public Optional<TokenUsage> decode(JsonNode usage) {
    if (usage == null || usage.isNull() || usage.isMissingNode()) {
      return Optional.empty();
    }

    if (!usage.isObject()) {
      throw new IllegalArgumentException("usage must be a JSON object");
    }

    Long promptTokens = count(usage, "prompt_tokens");
    Long outputTokens = count(usage, "completion_tokens");

    if (promptTokens == null || outputTokens == null) {
      return Optional.empty();
    }

    Long totalTokens = count(usage, "total_tokens");
    Long cacheReadTokens = count(usage.path("prompt_tokens_details"), "cached_tokens");
    Long reasoningTokens = count(usage.path("completion_tokens_details"), "reasoning_tokens");

    if (reasoningTokens != null && reasoningTokens > outputTokens) {
      throw new IllegalArgumentException("reasoning_tokens exceeds completion_tokens");
    }

    long cacheRead = cacheReadTokens == null ? 0L : cacheReadTokens;

    if (cacheRead > promptTokens) {
      throw new IllegalArgumentException("cached_tokens exceeds prompt_tokens");
    }

    // 缓存写入不是通用字段，这里不拆分，保持为 null 表示未直接报告。
    return Optional.of(new TokenUsage(
        promptTokens - cacheRead,
        outputTokens,
        totalTokens,
        cacheReadTokens,
        null,
        reasoningTokens
    ));
  }

  private static Long count(JsonNode parent, String field) {
    if (parent == null) {
      return null;
    }

    JsonNode value = parent.path(field);

    if (value.isMissingNode() || value.isNull()) {
      return null;
    }

    if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
      throw new IllegalArgumentException(field + " must be a non-negative long integer");
    }

    return value.longValue();
  }
}
