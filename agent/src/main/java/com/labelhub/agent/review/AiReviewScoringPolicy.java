package com.labelhub.agent.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.runtime.AgentRuntimeException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * 预审评分口径的唯一实现：校验规则、校验维度分并计算总分与裁决。
 *
 * <p>模型不再决定最终标签；本类只接受维度分，按权重和阈值做确定性计算。
 * 后端保留同样的实现作为权威兜底。
 */
@Component
public final class AiReviewScoringPolicy {

  public static final double DIMENSION_MAX_SCORE = 100.0;
  public static final double DEFAULT_PASS_THRESHOLD = 80.0;
  public static final double DEFAULT_NEED_HUMAN_THRESHOLD = 70.0;

  private static final double WEIGHT_SUM_TOLERANCE = 0.001;
  private static final double MAX_SCORE_TOLERANCE = 0.0001;
  private static final double ROUNDING_FACTOR = 10000.0;

  /** 校验规则快照，返回后续计算需要的维度与阈值。 */
  public Rule validateRule(JsonNode ruleSnapshot) {
    if (ruleSnapshot == null || !ruleSnapshot.isObject()) {
      throw ruleInvalid("ruleSnapshot must be an object");
    }

    JsonNode dimensionsNode = ruleSnapshot.path("dimensions");
    if (!dimensionsNode.isArray() || dimensionsNode.isEmpty()) {
      throw ruleInvalid("dimensions must not be empty");
    }

    List<Dimension> dimensions = new ArrayList<>();
    Set<String> keys = new HashSet<>();
    double weightSum = 0;

    for (JsonNode node : dimensionsNode) {
      if (node == null || !node.isObject()) {
        throw ruleInvalid("dimension must be an object");
      }

      JsonNode keyNode = node.get("key");
      if (keyNode == null || !keyNode.isTextual() || keyNode.asText().isBlank()) {
        throw ruleInvalid("dimension key must be a non-blank string");
      }
      String key = keyNode.asText();
      if (!keys.add(key)) {
        throw ruleInvalid("duplicate dimension key: " + key);
      }

      JsonNode weightNode = node.get("weight");
      if (weightNode == null || !weightNode.isNumber() || !Double.isFinite(weightNode.asDouble())) {
        throw ruleInvalid("dimension weight must be a finite number: " + key);
      }
      double weight = weightNode.asDouble();
      if (weight <= 0) {
        throw ruleInvalid("dimension weight must be positive: " + key);
      }

      double maxScore = DIMENSION_MAX_SCORE;
      JsonNode maxScoreNode = node.get("maxScore");
      if (maxScoreNode != null && !maxScoreNode.isNull()) {
        if (!maxScoreNode.isNumber() || !Double.isFinite(maxScoreNode.asDouble())) {
          throw ruleInvalid("dimension maxScore must be a finite number: " + key);
        }
        maxScore = maxScoreNode.asDouble();
      }
      if (Math.abs(maxScore - DIMENSION_MAX_SCORE) > MAX_SCORE_TOLERANCE) {
        throw ruleInvalid("dimension maxScore must be " + DIMENSION_MAX_SCORE + ": " + key);
      }

      weightSum += weight;
      dimensions.add(new Dimension(key, weight, maxScore));
    }

    if (Math.abs(weightSum - 1.0) > WEIGHT_SUM_TOLERANCE) {
      throw ruleInvalid("dimension weights must sum to 1");
    }

    double passThreshold = threshold(ruleSnapshot, "passThreshold", DEFAULT_PASS_THRESHOLD);
    double needHumanThreshold = threshold(
        ruleSnapshot, "needHumanThreshold", DEFAULT_NEED_HUMAN_THRESHOLD);
    if (passThreshold < needHumanThreshold) {
      throw ruleInvalid("passThreshold must be greater than or equal to needHumanThreshold");
    }

    return new Rule(dimensions, passThreshold, needHumanThreshold);
  }

  /** 校验分数并计算总分与裁决。 */
  public Result score(JsonNode scores, Rule rule) {
    Objects.requireNonNull(rule, "rule");

    if (scores == null || !scores.isObject()) {
      throw outputInvalid("scores must be an object");
    }

    Set<String> expectedKeys = new HashSet<>();
    for (Dimension dimension : rule.dimensions()) {
      expectedKeys.add(dimension.key());
    }

    Set<String> actualKeys = new HashSet<>();
    Iterator<String> fieldNames = scores.fieldNames();
    while (fieldNames.hasNext()) {
      String key = fieldNames.next();
      if (!expectedKeys.contains(key)) {
        throw outputInvalid("scores contains unknown dimension: " + key);
      }
      actualKeys.add(key);
    }

    if (actualKeys.size() != expectedKeys.size()) {
      Set<String> missing = new HashSet<>(expectedKeys);
      missing.removeAll(actualKeys);
      throw outputInvalid("scores is missing dimension: " + String.join(",", missing));
    }

    double total = 0;
    for (Dimension dimension : rule.dimensions()) {
      JsonNode value = scores.get(dimension.key());
      if (value == null || !value.isNumber() || !Double.isFinite(value.asDouble())) {
        throw outputInvalid("score must be a finite number: " + dimension.key());
      }
      double score = value.asDouble();
      if (score < 0 || score > dimension.maxScore()) {
        throw outputInvalid("score out of range: " + dimension.key());
      }
      total += score * dimension.weight();
    }

    double rounded = Math.round(total * ROUNDING_FACTOR) / ROUNDING_FACTOR;
    return new Result(rounded, resolveDecision(rounded, rule));
  }

  private double threshold(JsonNode ruleSnapshot, String field, double fallback) {
    JsonNode node = ruleSnapshot.get(field);
    if (node == null || node.isNull()) {
      return fallback;
    }
    if (!node.isNumber() || !Double.isFinite(node.asDouble())) {
      throw ruleInvalid(field + " must be a finite number");
    }
    double value = node.asDouble();
    if (value <= 0) {
      return fallback;
    }
    if (value > DIMENSION_MAX_SCORE) {
      throw ruleInvalid(field + " must be between 0 and " + DIMENSION_MAX_SCORE);
    }
    return value;
  }

  private String resolveDecision(double totalScore, Rule rule) {
    if (totalScore >= rule.passThreshold()) {
      return "PASS";
    }
    if (totalScore >= rule.needHumanThreshold()) {
      return "NEED_HUMAN_REVIEW";
    }
    return "REJECT";
  }

  private AgentRuntimeException ruleInvalid(String message) {
    return new AgentRuntimeException(
        AgentRuntimeException.RULE_INVALID, message, null, false);
  }

  private AgentRuntimeException outputInvalid(String message) {
    return new AgentRuntimeException(
        AgentRuntimeException.OUTPUT_INVALID, message, null, true);
  }

  /** 校验后的规则视图。 */
  public record Rule(
      List<Dimension> dimensions,
      double passThreshold,
      double needHumanThreshold
  ) {

    public Rule {
      dimensions = List.copyOf(dimensions);
    }
  }

  /** 单个评分维度。 */
  public record Dimension(String key, double weight, double maxScore) {}

  /** 确定性计算结果。 */
  public record Result(double totalScore, String decision) {}
}
