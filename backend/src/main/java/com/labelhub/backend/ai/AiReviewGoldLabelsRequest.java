package com.labelhub.backend.ai;

import java.util.List;
import java.util.Map;

/** gold 标签请求；expectedScores 为 null 表示无分数标注，expectedFieldPaths 为 null 表示无字段标注。 */
public record AiReviewGoldLabelsRequest(
    Map<String, Double> expectedScores,
    List<String> expectedFieldPaths) {}
