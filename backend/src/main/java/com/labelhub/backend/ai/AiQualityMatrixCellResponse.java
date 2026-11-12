package com.labelhub.backend.ai;

/** 裁决矩阵的一格。响应固定补零为 3 个 AI 决策 × 4 个人工裁决 = 12 格。 */
public record AiQualityMatrixCellResponse(
    String aiDecision,
    String humanDecision,
    long count) {}