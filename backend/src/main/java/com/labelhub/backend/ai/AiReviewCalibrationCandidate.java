package com.labelhub.backend.ai;

import java.util.Map;

/** 一个基线或候选参数组合及其在冻结 gold 上的指标。 */
public record AiReviewCalibrationCandidate(
    Map<String, Double> weights,
    double passThreshold,
    double needHumanThreshold,
    AiReviewCalibrationMetrics metrics) {}
