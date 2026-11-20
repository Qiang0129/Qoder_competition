package com.labelhub.agent.model;

/**
 * 只读运行态路由配置，由 system_agent 从 {@code GET /api/ai-review/model-routing/runtime} 拉取。
 *
 * <p>primary/fallback 含真实 apiKey 与 apiBaseUrl，仅供运行时调用与安全快照（会剔除凭据）使用。
 * {@code toString} 必须完全隐藏 apiKey 与原始端点：端点 URL 可能携带 query 凭据，因此连地址都不回显。
 */
public record AiReviewModelRoutingRuntimeResponse(
    Model primary,
    Model fallback,
    Policy policy) {

  public record Model(
      String configId,
      String apiBaseUrl,
      boolean useFullUrl,
      String modelName,
      String reasoningEffort,
      String wireApi,
      int workerConcurrency,
      String apiKey) {

    @Override
    public String toString() {
      return "Model[configId=" + configId
          + ", apiBaseUrl=<redacted>"
          + ", useFullUrl=" + useFullUrl
          + ", modelName=" + modelName
          + ", reasoningEffort=" + reasoningEffort
          + ", wireApi=" + wireApi
          + ", workerConcurrency=" + workerConcurrency
          + ", apiKey=<redacted>]";
    }
  }

  public record Policy(
      String policyVersion,
      int revision,
      boolean fallbackOnFailure,
      boolean verifyWithFallback) {}
}
