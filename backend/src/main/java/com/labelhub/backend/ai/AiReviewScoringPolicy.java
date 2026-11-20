package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.backend.auth.ApiException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpStatus;

/**
 * 后端权威评分口径：校验维度与分数，按权重和阈值计算总分与裁决。
 *
 * <p>Agent 侧有同口径实现用于 Preview 和离线评估；本类负责最终写回时的兜底，
 * 防止旧版 Agent 或异常请求写入模型自算的矛盾结果。
 */
final class AiReviewScoringPolicy {

  static final double DIMENSION_MAX_SCORE = 100.0;
  static final double DEFAULT_PASS_THRESHOLD = 80.0;
  static final double DEFAULT_NEED_HUMAN_THRESHOLD = 70.0;

  private static final double WEIGHT_SUM_TOLERANCE = 0.001;
  private static final double MAX_SCORE_TOLERANCE = 0.0001;
  private static final double ROUNDING_FACTOR = 10000.0;

  Result score(
      JsonNode scores,
      List<AiReviewDimension> dimensions,
      double passThreshold,
      double needHumanThreshold
  ) {
    validateRule(dimensions, passThreshold, needHumanThreshold);
    validateScores(scores, dimensions);

    double total = 0;
    for (AiReviewDimension dimension : dimensions) {
      total += scores.get(dimension.key()).asDouble() * dimension.weight();
    }

    double rounded = Math.round(total * ROUNDING_FACTOR) / ROUNDING_FACTOR;
    String decision = resolveDecision(rounded, passThreshold, needHumanThreshold);
    return new Result(rounded, decision);
  }

  void validateRule(
      List<AiReviewDimension> dimensions,
      double passThreshold,
      double needHumanThreshold
  ) {
    if (dimensions == null || dimensions.isEmpty()) {
      throw ruleInvalid("at least one dimension is required");
    }

    Set<String> keys = new HashSet<>();
    double weightSum = 0;

    for (AiReviewDimension dimension : dimensions) {
      if (dimension == null || dimension.key() == null || dimension.key().isBlank()) {
        throw ruleInvalid("dimension key must not be blank");
      }
      if (!keys.add(dimension.key())) {
        throw ruleInvalid("duplicate dimension key: " + dimension.key());
      }
      if (!Double.isFinite(dimension.weight()) || dimension.weight() <= 0) {
        throw ruleInvalid("dimension weight must be positive: " + dimension.key());
      }
      if (!Double.isFinite(dimension.maxScore())
          || Math.abs(dimension.maxScore() - DIMENSION_MAX_SCORE) > MAX_SCORE_TOLERANCE) {
        throw ruleInvalid("dimension maxScore must be " + DIMENSION_MAX_SCORE + ": " + dimension.key());
      }
      weightSum += dimension.weight();
    }

    if (Math.abs(weightSum - 1.0) > WEIGHT_SUM_TOLERANCE) {
      throw ruleInvalid("dimension weights must sum to 1");
    }
    if (!Double.isFinite(passThreshold) || passThreshold <= 0
        || passThreshold > DIMENSION_MAX_SCORE) {
      throw ruleInvalid("passThreshold must be between 0 and " + DIMENSION_MAX_SCORE);
    }
    if (!Double.isFinite(needHumanThreshold) || needHumanThreshold <= 0
        || needHumanThreshold > DIMENSION_MAX_SCORE) {
      throw ruleInvalid("needHumanThreshold must be between 0 and " + DIMENSION_MAX_SCORE);
    }
    if (passThreshold < needHumanThreshold) {
      throw ruleInvalid("passThreshold must be greater than or equal to needHumanThreshold");
    }
  }

  void validateScores(JsonNode scores, List<AiReviewDimension> dimensions) {
    if (scores == null || !scores.isObject()) {
      throw invalidResult("scores must be an object");
    }

    Set<String> expectedKeys = new HashSet<>();
    for (AiReviewDimension dimension : dimensions) {
      expectedKeys.add(dimension.key());
    }

    Set<String> actualKeys = new HashSet<>();
    Iterator<String> fieldNames = scores.fieldNames();
    while (fieldNames.hasNext()) {
      String key = fieldNames.next();
      if (!expectedKeys.contains(key)) {
        throw invalidResult("scores contains unknown dimension: " + key);
      }
      actualKeys.add(key);
    }

    if (actualKeys.size() != expectedKeys.size()) {
      Set<String> missing = new HashSet<>(expectedKeys);
      missing.removeAll(actualKeys);
      throw invalidResult("scores is missing dimension: " + String.join(",", missing));
    }

    for (AiReviewDimension dimension : dimensions) {
      JsonNode value = scores.get(dimension.key());
      if (value == null || !value.isNumber() || !Double.isFinite(value.asDouble())) {
        throw invalidResult("score must be a finite number: " + dimension.key());
      }
      double score = value.asDouble();
      if (score < 0 || score > dimension.maxScore()) {
        throw invalidResult("score out of range for dimension " + dimension.key());
      }
    }
  }

  /** 包级可见，供校准服务按同一口径对已算出的总分重复裁决不同阈值组合。 */
  String resolveDecision(
      double totalScore,
      double passThreshold,
      double needHumanThreshold
  ) {
    if (totalScore >= passThreshold) {
      return "PASS";
    }
    if (totalScore >= needHumanThreshold) {
      return "NEED_HUMAN_REVIEW";
    }
    return "REJECT";
  }

  private ApiException ruleInvalid(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", message);
  }

  private ApiException invalidResult(String message) {
    return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RESULT", message);
  }

  /** 确定性计算结果。 */
  record Result(double totalScore, String decision) {}
}
