package com.labelhub.agent.runtime;

/**
 * 模型调用所需的运行时凭证与端点。
 *
 * <p>取值来源固定为后端下发的 active 模型配置（前端“模型配置”页维护），缺失时回退环境变量 {@code LABELHUB_LLM_*}。
 * 本记录会被日志间接引用，禁止在 {@code toString} 或异常信息中输出 {@code apiKey}。
 */
public record ModelConfig(
    String baseUrl,
    boolean useFullUrl,
    String apiKey,
    String model,
    String reasoningEffort,
    String wireApi,
    long timeoutMs) {

  @Override
  public String toString() {
    // apiKey 与 baseUrl 均为敏感凭证（baseUrl 可能携带 userInfo/query/fragment 中的 URL 凭据），
    // 任何日志/异常路径都不得带出其原始值。
    return "ModelConfig[baseUrl=<redacted>"
        + ", useFullUrl=" + useFullUrl
        + ", apiKey=<redacted>"
        + ", model=" + model
        + ", reasoningEffort=" + reasoningEffort
        + ", wireApi=" + wireApi
        + ", timeoutMs=" + timeoutMs + "]";
  }
}
