package com.labelhub.backend.ai;

/**
 * 阈值/权重校准请求。
 *
 * <p>taskId 保留为字符串，便于服务端显式校验正整数；version 为规则版本号。
 */
public record AiReviewCalibrationRequest(
    String taskId,
    Integer version,
    Double maxFalseRejectRate,
    Double minCoverage,
    Integer thresholdStep) {}
