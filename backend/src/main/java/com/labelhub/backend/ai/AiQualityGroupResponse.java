package com.labelhub.backend.ai;

/** 按规则或任务分组的质量指标，全部出自评估窗口，与概览的裁决矩阵同源。 */
public record AiQualityGroupResponse(
    String groupKey,
    String groupName,
    String ruleVersion,
    long reviewedSamples,
    long rejectSamples,
    long falseRejectCount,
    long passSamples,
    long missCount,
    long needHumanCount,
    // 分组堆叠图要画一致「数」，只给 rate 会让前端反推并引入舍入误差
    long strictAgreeCount,
    double falseRejectRate,
    double missRate,
    double agreementRate) {}