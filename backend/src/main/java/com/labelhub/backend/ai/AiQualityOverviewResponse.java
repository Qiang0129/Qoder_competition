package com.labelhub.backend.ai;

import java.util.List;

/**
 * AI 预审质量概览。
 *
 * <p>两组计数来自不同时间窗口，数值可能不同，这是预期行为：
 * 评估窗口按人工裁决时间统计已复核样本；出结论窗口按 job 出结论时间统计全部样本（含未复核）。
 */
public record AiQualityOverviewResponse(
    int windowDays,
    // 评估窗口：hr.created_at ∈ [start, end)
    long reviewedSamples,
    // 误杀率与漏检率各自的分母，前端卡片副标题直接展示，避免前端再对矩阵求和复制口径
    long rejectSamples,
    long passSamples,
    long falseRejectCount,
    long missCount,
    long strictAgreeCount,
    double falseRejectRate,
    double missRate,
    double agreementRate,
    List<AiQualityMatrixCellResponse> matrix,
    // 出结论窗口：COALESCE(finished_at, result_created_at) ∈ [start, end)
    long decidedSamples,
    long decidedNeedHumanCount,
    double needHumanRate,
    long passTotal,
    long passReviewed,
    double passSamplingCoverage) {}