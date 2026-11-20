package com.labelhub.agent.model;

/**
 * claim-next 请求体。
 *
 * @param heartbeatEnabled 声明本 agent 支持心跳续租；后端据此决定是否设置租约。
 *     老 agent 不发送该字段，后端不设租约，回收器也就不会误回收其任务。
 * @param contextSnapshotEnabled 声明本 agent 支持 few-shot 上下文快照；为 null 时默认开启。
 */
public record AiReviewJobClaimRequest(Boolean heartbeatEnabled, Boolean contextSnapshotEnabled) {

  public AiReviewJobClaimRequest(Boolean heartbeatEnabled) {
    this(heartbeatEnabled, true);
  }

  public AiReviewJobClaimRequest {
    contextSnapshotEnabled = contextSnapshotEnabled == null ? true : contextSnapshotEnabled;
  }
}
