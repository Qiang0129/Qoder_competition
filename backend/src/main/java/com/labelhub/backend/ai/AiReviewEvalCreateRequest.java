package com.labelhub.backend.ai;

import java.util.List;

/** 创建一次离线 A/B 评估；版本号来自规则版本历史。dataset 缺省 live，gold 可选显式 sampleIds。 */
public record AiReviewEvalCreateRequest(
    Integer baselineVersion,
    Integer candidateVersion,
    String taskId,
    Integer sampleLimit,
    String reason,
    String dataset,
    List<String> sampleIds) {

  public AiReviewEvalCreateRequest(
      Integer baselineVersion,
      Integer candidateVersion,
      String taskId,
      Integer sampleLimit,
      String reason) {
    this(baselineVersion, candidateVersion, taskId, sampleLimit, reason, null, null);
  }
}
