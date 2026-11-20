package com.labelhub.backend.ai;

/**
 * 只读运行态路由配置，供 system_agent 拉取。
 * primary/fallback 包含真实 apiKey（仅通过受保护接口返回），
 * 其 toString 已脱敏，避免误入日志。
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
          + ", apiBaseUrl=<configured>"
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
