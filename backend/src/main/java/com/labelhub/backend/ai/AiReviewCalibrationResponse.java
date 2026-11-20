package com.labelhub.backend.ai;

import java.util.List;

/** 阈值/权重校准响应；candidates 最多 10 条，recommendation 为其中最优先候选或 null。 */
public record AiReviewCalibrationResponse(
    AiReviewCalibrationManifest manifest,
    AiReviewCalibrationConstraints constraints,
    AiReviewCalibrationCandidate baseline,
    List<AiReviewCalibrationCandidate> candidates,
    AiReviewCalibrationCandidate recommendation,
    int candidateCount,
    boolean searchTruncated,
    List<String> warnings) {}
