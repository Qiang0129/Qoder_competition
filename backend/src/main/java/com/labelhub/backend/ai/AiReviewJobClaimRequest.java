package com.labelhub.backend.ai;

/**
 * claim-next 请求体。
 *
 * @param heartbeatEnabled agent 声明自己支持心跳续租。为 null 或 false 时不设租约，
 *     回收器因此不会回收老 agent 持有的任务，保证滚动升级安全。
 * @param contextSnapshotEnabled agent 声明自己支持 few-shot 上下文。为 true 时首次领取会在
 *     锁事务内检索并冻结上下文，重试复用已冻结值；未声明时只领取尚未冻结上下文的任务。
 */
public record AiReviewJobClaimRequest(
    Boolean heartbeatEnabled,
    Boolean contextSnapshotEnabled) {

  /** 兼容老 agent 只传 heartbeatEnabled 的调用方。 */
  public AiReviewJobClaimRequest(Boolean heartbeatEnabled) {
    this(heartbeatEnabled, null);
  }
}