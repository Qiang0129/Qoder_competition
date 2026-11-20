package com.labelhub.backend.ai;

/** 校准指标；对应分母不存在时比率为 null，不捏造 0 率。 */
public record AiReviewCalibrationMetrics(
    Double falseRejectRate,
    Double falsePassRate,
    Double strictAgreementRate,
    Double needHumanRate,
    Double coverage) {}
