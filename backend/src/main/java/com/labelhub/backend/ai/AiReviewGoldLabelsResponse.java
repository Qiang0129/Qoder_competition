package com.labelhub.backend.ai;

import java.util.List;
import java.util.Map;

public record AiReviewGoldLabelsResponse(
    String sampleId,
    Map<String, Double> expectedScores,
    List<String> expectedFieldPaths,
    String labelsHash) {}
