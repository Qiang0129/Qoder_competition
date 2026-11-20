package com.labelhub.backend.ai;

/** 本次校准实际使用的约束（默认值已归一化）。 */
public record AiReviewCalibrationConstraints(
    double maxFalseRejectRate,
    double minCoverage,
    int thresholdStep) {}
