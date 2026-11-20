package com.labelhub.backend.ai;

import java.util.List;
import java.util.Map;

/** 冻结样本与规则版本的内容指纹；哈希不含时间。 */
public record AiReviewCalibrationManifest(
    String policyVersion,
    List<String> sampleIds,
    String sampleHash,
    int eligibleCount,
    int excludedCount,
    Map<String, Integer> exclusionReasons,
    int approveCount,
    int rejectCount,
    int ruleVersion,
    String ruleHash,
    String createdAt) {}
