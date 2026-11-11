package com.labelhub.backend.ai;

/**
 * claim-next 请求体。
 *
 * @param heartbeatEnabled agent 声明自己支持心跳续租。为 null 或 false 时不设租约，
 *     回收器因此不会回收老 agent 持有的任务，保证滚动升级安全。
 */
public record AiReviewJobClaimRequest(Boolean heartbeatEnabled) {}