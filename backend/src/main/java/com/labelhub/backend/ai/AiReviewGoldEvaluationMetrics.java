package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 金标评测指标纯计算：从冻结 context 与评估 items 计算 gold 指标。
 *
 * <p>只做确定性统计，不访问数据库、不改业务状态。空分母/无可比样本统一输出 null，
 * 不输出假 0 或假 100%；失败与缺失项计入全部固定样本分母，成功项按唯一 annotation/version
 * 匹配去重后进入分子。
 */
public final class AiReviewGoldEvaluationMetrics {

  private static final int CONFIDENCE_BUCKETS = 10;
  private static final double ROUNDING_FACTOR = 10000.0;

  private AiReviewGoldEvaluationMetrics() {}

  /** 返回 gold 指标节点 {bootstrap,sampleCount,approveCount,rejectCount,baseline,candidate}。 */
  public static ObjectNode build(
      ObjectMapper mapper,
      List<AiReviewEvalRepository.EvalItemRecord> items,
      JsonNode context) {
    ObjectNode gold = mapper.createObjectNode();

    JsonNode ctx = context == null || context.isNull() ? mapper.nullNode() : context;
    boolean bootstrap = ctx.path("bootstrap").asBoolean(false);
    int baselineVersion = ctx.path("baselineVersion").asInt(0);
    int candidateVersion = ctx.path("candidateVersion").asInt(0);

    Map<Long, AiReviewEvalRepository.EvalItemRecord> baselineItems =
        indexByAnnotation(items, baselineVersion);
    Map<Long, AiReviewEvalRepository.EvalItemRecord> candidateItems =
        (bootstrap && baselineVersion == candidateVersion)
            ? baselineItems
            : indexByAnnotation(items, candidateVersion);

    JsonNode samples = ctx.path("samples");
    int sampleCount = samples.isArray() ? samples.size() : 0;

    VersionStats baseline = new VersionStats();
    VersionStats candidate = new VersionStats();
    long approveCount = 0;
    long rejectCount = 0;

    if (samples.isArray()) {
      for (JsonNode sample : samples) {
        if (sample == null || !sample.isObject()) {
          continue;
        }
        Long annotationId = parseLong(sample.path("annotationId"));
        ExpectedClass expectedClass = classify(textOrNull(sample, "expectedDecision"));
        if (expectedClass == ExpectedClass.APPROVE) {
          approveCount++;
        } else if (expectedClass == ExpectedClass.REJECT) {
          rejectCount++;
        }
        JsonNode expectedScores = sample.path("expectedScores");
        JsonNode expectedFieldPaths = sample.path("expectedFieldPaths");

        AiReviewEvalRepository.EvalItemRecord baselineItem =
            annotationId == null ? null : baselineItems.get(annotationId);
        AiReviewEvalRepository.EvalItemRecord candidateItem =
            annotationId == null ? null : candidateItems.get(annotationId);

        baseline.add(mapper, baselineItem, expectedClass, expectedScores, expectedFieldPaths);
        candidate.add(mapper, candidateItem, expectedClass, expectedScores, expectedFieldPaths);
      }
    }

    gold.put("bootstrap", bootstrap);
    gold.put("sampleCount", sampleCount);
    gold.put("approveCount", approveCount);
    gold.put("rejectCount", rejectCount);
    gold.set("baseline", baseline.toJson(mapper, sampleCount, approveCount, rejectCount));
    gold.set("candidate", candidate.toJson(mapper, sampleCount, approveCount, rejectCount));
    return gold;
  }

  private static Map<Long, AiReviewEvalRepository.EvalItemRecord> indexByAnnotation(
      List<AiReviewEvalRepository.EvalItemRecord> items, int version) {
    Map<Long, AiReviewEvalRepository.EvalItemRecord> index = new HashMap<>();
    if (items == null) {
      return index;
    }
    for (AiReviewEvalRepository.EvalItemRecord item : items) {
      if (item == null || item.ruleVersion() != version) {
        continue;
      }
      AiReviewEvalRepository.EvalItemRecord existing = index.get(item.annotationId());
      if (existing == null || (!isSuccess(existing) && isSuccess(item))) {
        index.put(item.annotationId(), item);
      }
    }
    return index;
  }

  private static boolean isSuccess(AiReviewEvalRepository.EvalItemRecord item) {
    return item != null && "success".equals(item.status());
  }

  private static Long parseLong(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    try {
      String text = node.isTextual() ? node.asText() : node.toString();
      if (text == null || text.isBlank()) {
        return null;
      }
      return Long.parseLong(text.trim());
    } catch (NumberFormatException exception) {
      return null;
    }
  }

  private static String textOrNull(JsonNode node, String field) {
    if (node == null || !node.has(field)) {
      return null;
    }
    JsonNode value = node.get(field);
    if (value == null || value.isNull() || !value.isTextual()) {
      return null;
    }
    return value.asText();
  }

  private static JsonNode readJson(ObjectMapper mapper, String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      return mapper.readTree(json);
    } catch (Exception exception) {
      return null;
    }
  }

  private enum ExpectedClass {
    APPROVE,
    REJECT,
    UNLABELED
  }

  private static ExpectedClass classify(String expectedDecision) {
    if (expectedDecision == null) {
      return ExpectedClass.UNLABELED;
    }
    return switch (expectedDecision.trim()) {
      case "PASS", "approve" -> ExpectedClass.APPROVE;
      case "REJECT", "return", "revise" -> ExpectedClass.REJECT;
      default -> ExpectedClass.UNLABELED;
    };
  }

  /** 严格一致：PASS 对应 approve，REJECT 对应 return/revise。 */
  private static boolean agrees(String decision, ExpectedClass expectedClass) {
    if (expectedClass == ExpectedClass.APPROVE) {
      return "PASS".equals(decision);
    }
    if (expectedClass == ExpectedClass.REJECT) {
      return "REJECT".equals(decision);
    }
    return false;
  }

  private static String canonicalPath(String raw) {
    if (raw == null) {
      return null;
    }
    String trimmed = raw.trim();
    if (trimmed.isEmpty()) {
      return null;
    }
    if (trimmed.startsWith("/")) {
      String[] tokens = trimmed.substring(1).split("/", -1);
      StringBuilder canonical = new StringBuilder();
      for (String token : tokens) {
        String decoded = decodeToken(token);
        if (decoded == null) {
          return null;
        }
        canonical.append('/').append(escapeToken(decoded));
      }
      return canonical.toString();
    }
    return "/" + escapeToken(trimmed);
  }

  /** RFC 6901 解码：~1 -> /，~0 -> ~；非法 ~ 序列保守返回 null。 */
  private static String decodeToken(String token) {
    StringBuilder decoded = new StringBuilder();
    int index = 0;
    while (index < token.length()) {
      char current = token.charAt(index);
      if (current != '~') {
        decoded.append(current);
        index++;
        continue;
      }
      if (index + 1 >= token.length()) {
        return null;
      }
      char next = token.charAt(index + 1);
      if (next == '0') {
        decoded.append('~');
      } else if (next == '1') {
        decoded.append('/');
      } else {
        return null;
      }
      index += 2;
    }
    return decoded.toString();
  }

  private static String escapeToken(String token) {
    return token.replace("~", "~0").replace("/", "~1");
  }

  private static Set<String> canonicalFieldPaths(JsonNode array) {
    Set<String> paths = new LinkedHashSet<>();
    if (array == null || !array.isArray()) {
      return paths;
    }
    for (JsonNode element : array) {
      if (element == null || !element.isTextual()) {
        continue;
      }
      String canonical = canonicalPath(element.asText());
      if (canonical != null) {
        paths.add(canonical);
      }
    }
    return paths;
  }

  private static Set<String> predictedFieldPaths(
      ObjectMapper mapper, AiReviewEvalRepository.EvalItemRecord item) {
    Set<String> paths = new LinkedHashSet<>();
    if (item == null) {
      return paths;
    }
    JsonNode issues = readJson(mapper, item.fieldIssuesJson());
    if (issues == null || !issues.isArray()) {
      return paths;
    }
    for (JsonNode issue : issues) {
      if (issue == null || !issue.isObject()) {
        continue;
      }
      String fieldPath = textOrNull(issue, "fieldPath");
      String fieldName = textOrNull(issue, "fieldName");
      String raw = fieldPath == null || fieldPath.isBlank() ? fieldName : fieldPath;
      if (raw == null || raw.isBlank()) {
        continue;
      }
      String canonical = canonicalPath(raw);
      if (canonical != null) {
        paths.add(canonical);
      }
    }
    return paths;
  }

  private static boolean finiteScore(JsonNode node) {
    if (node == null || !node.isNumber()) {
      return false;
    }
    double value = node.asDouble();
    return Double.isFinite(value) && value >= 0 && value <= 100;
  }

  private static double round4(double value) {
    return Math.round(value * ROUNDING_FACTOR) / ROUNDING_FACTOR;
  }

  private static void putRate(ObjectNode node, String field, long numerator, long denominator) {
    if (denominator <= 0) {
      node.putNull(field);
    } else {
      node.put(field, round4((double) numerator / (double) denominator));
    }
  }

  private static void putAverage(ObjectNode node, String field, long sum, long count) {
    if (count <= 0) {
      node.putNull(field);
    } else {
      node.put(field, round4((double) sum / (double) count));
    }
  }

  private static final class VersionStats {

    private long successCount;
    private long decisiveCount;
    private long needHumanCount;
    private long falseRejectCount;
    private long falsePassCount;
    private long strictCorrectCount;
    private long tokenSum;
    private long tokenCount;
    private long latencySum;
    private long latencyCount;

    private long fieldTruePositive;
    private long fieldFalsePositive;
    private long fieldFalseNegative;
    private long fieldLabeledSamples;

    private long scoreComparedDimensions;
    private double scoreAbsErrorSum;

    private long confidenceSamples;
    private final long[] confidenceCount = new long[CONFIDENCE_BUCKETS];
    private final double[] confidenceSum = new double[CONFIDENCE_BUCKETS];
    private final long[] confidenceCorrect = new long[CONFIDENCE_BUCKETS];

    private void add(
        ObjectMapper mapper,
        AiReviewEvalRepository.EvalItemRecord item,
        ExpectedClass expectedClass,
        JsonNode expectedScores,
        JsonNode expectedFieldPaths) {
      boolean success = isSuccess(item);
      if (success) {
        successCount++;
      }
      String decision = item == null ? null : item.decision();
      if (success && decision != null) {
        switch (decision) {
          case "PASS" -> {
            decisiveCount++;
            if (expectedClass == ExpectedClass.REJECT) {
              falsePassCount++;
            } else if (expectedClass == ExpectedClass.APPROVE) {
              strictCorrectCount++;
            }
          }
          case "REJECT" -> {
            decisiveCount++;
            if (expectedClass == ExpectedClass.APPROVE) {
              falseRejectCount++;
            } else if (expectedClass == ExpectedClass.REJECT) {
              strictCorrectCount++;
            }
          }
          case "NEED_HUMAN_REVIEW" -> needHumanCount++;
          default -> {
            // 未知 decision 只计入成功数，不进入质量分母。
          }
        }
      }
      if (success) {
        if (item.totalTokens() != null && item.totalTokens() >= 0) {
          tokenSum += item.totalTokens();
          tokenCount++;
        }
        if (item.latencyMs() != null && item.latencyMs() >= 0) {
          latencySum += item.latencyMs();
          latencyCount++;
        }
      }
      addFieldIssues(mapper, item, expectedFieldPaths);
      addScoreMae(mapper, item, expectedScores);
      addConfidence(mapper, item, decision, expectedClass);
    }

    private void addFieldIssues(
        ObjectMapper mapper, AiReviewEvalRepository.EvalItemRecord item, JsonNode expectedFieldPaths) {
      if (expectedFieldPaths == null || !expectedFieldPaths.isArray()) {
        return;
      }
      fieldLabeledSamples++;
      Set<String> expected = canonicalFieldPaths(expectedFieldPaths);
      Set<String> predicted =
          isSuccess(item) ? predictedFieldPaths(mapper, item) : Set.<String>of();
      long truePositive = 0;
      long falsePositive = 0;
      long falseNegative = 0;
      for (String path : expected) {
        if (predicted.contains(path)) {
          truePositive++;
        } else {
          falseNegative++;
        }
      }
      for (String path : predicted) {
        if (!expected.contains(path)) {
          falsePositive++;
        }
      }
      fieldTruePositive += truePositive;
      fieldFalsePositive += falsePositive;
      fieldFalseNegative += falseNegative;
    }

    private void addScoreMae(
        ObjectMapper mapper, AiReviewEvalRepository.EvalItemRecord item, JsonNode expectedScores) {
      if (expectedScores == null || !expectedScores.isObject() || !isSuccess(item)) {
        return;
      }
      JsonNode predicted = readJson(mapper, item.scoresJson());
      if (predicted == null || !predicted.isObject()) {
        return;
      }
      Iterator<String> dimensions = expectedScores.fieldNames();
      while (dimensions.hasNext()) {
        String dimension = dimensions.next();
        JsonNode expectedNode = expectedScores.get(dimension);
        if (!finiteScore(expectedNode)) {
          continue;
        }
        JsonNode predictedNode = predicted.get(dimension);
        if (!finiteScore(predictedNode)) {
          continue;
        }
        scoreAbsErrorSum += Math.abs(predictedNode.asDouble() - expectedNode.asDouble());
        scoreComparedDimensions++;
      }
    }

    private void addConfidence(
        ObjectMapper mapper,
        AiReviewEvalRepository.EvalItemRecord item,
        String decision,
        ExpectedClass expectedClass) {
      if (expectedClass == ExpectedClass.UNLABELED || !isSuccess(item)) {
        return;
      }
      JsonNode snapshot = readJson(mapper, item.executionSnapshotJson());
      JsonNode confidence =
          snapshot == null ? null : snapshot.path("verification").path("confidence");
      if (confidence == null || !confidence.isNumber()) {
        return;
      }
      double value = confidence.asDouble();
      if (!Double.isFinite(value) || value < 0 || value > 1) {
        return;
      }
      int bucket = (int) Math.floor(value * CONFIDENCE_BUCKETS);
      if (bucket >= CONFIDENCE_BUCKETS) {
        bucket = CONFIDENCE_BUCKETS - 1;
      }
      if (bucket < 0) {
        bucket = 0;
      }
      confidenceSamples++;
      confidenceCount[bucket]++;
      confidenceSum[bucket] += value;
      if (agrees(decision, expectedClass)) {
        confidenceCorrect[bucket]++;
      }
    }

    private ObjectNode toJson(
        ObjectMapper mapper, long sampleCount, long approveCount, long rejectCount) {
      ObjectNode node = mapper.createObjectNode();
      node.put("successCount", successCount);
      putRate(node, "completionRate", successCount, sampleCount);
      putRate(node, "falseRejectRate", falseRejectCount, approveCount);
      putRate(node, "falsePassRate", falsePassCount, rejectCount);
      putRate(node, "strictAgreementRate", strictCorrectCount, sampleCount);
      putRate(node, "coverage", decisiveCount, sampleCount);
      putRate(node, "needHumanRate", needHumanCount, sampleCount);
      putAverage(node, "avgTotalTokens", tokenSum, tokenCount);
      putAverage(node, "avgLatencyMs", latencySum, latencyCount);

      long precisionDenominator = fieldTruePositive + fieldFalsePositive;
      long recallDenominator = fieldTruePositive + fieldFalseNegative;
      putRate(node, "fieldIssuePrecision", fieldTruePositive, precisionDenominator);
      putRate(node, "fieldIssueRecall", fieldTruePositive, recallDenominator);
      node.put("fieldTruePositive", fieldTruePositive);
      node.put("fieldFalsePositive", fieldFalsePositive);
      node.put("fieldFalseNegative", fieldFalseNegative);
      node.put("fieldLabeledSamples", fieldLabeledSamples);

      if (scoreComparedDimensions == 0) {
        node.putNull("scoreMAE");
      } else {
        node.put("scoreMAE", round4(scoreAbsErrorSum / scoreComparedDimensions));
      }
      node.put("comparedDimensions", scoreComparedDimensions);

      node.put("confidenceSamples", confidenceSamples);
      if (confidenceSamples == 0) {
        node.putNull("confidenceECE");
        node.putNull("confidenceBuckets");
      } else {
        ArrayNode buckets = mapper.createArrayNode();
        double ece = 0;
        for (int i = 0; i < CONFIDENCE_BUCKETS; i++) {
          ObjectNode bucket = mapper.createObjectNode();
          bucket.put("count", confidenceCount[i]);
          if (confidenceCount[i] == 0) {
            bucket.putNull("avgConfidence");
            bucket.putNull("accuracy");
          } else {
            double avgConfidence = confidenceSum[i] / confidenceCount[i];
            double accuracy = (double) confidenceCorrect[i] / confidenceCount[i];
            bucket.put("avgConfidence", round4(avgConfidence));
            bucket.put("accuracy", round4(accuracy));
            ece += ((double) confidenceCount[i] / confidenceSamples)
                * Math.abs(accuracy - avgConfidence);
          }
          buckets.add(bucket);
        }
        node.put("confidenceECE", round4(ece));
        node.set("confidenceBuckets", buckets);
      }
      return node;
    }
  }
}
