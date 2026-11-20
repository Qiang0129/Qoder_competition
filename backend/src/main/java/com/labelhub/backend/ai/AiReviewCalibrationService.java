package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 在固定 gold 样本上离线校准阈值与权重。
 *
 * <p>纯只读、无模型调用；一次读取 gold 后冻结为内存快照，候选循环不再查库。
 * 裁决复用以确定性评分为准，并沿用第 4 项核验守卫：需要核验但证据不足时降级
 * NEED_HUMAN_REVIEW，不能把转人工样本计入 coverage 以美化推荐。
 */
@Service
public class AiReviewCalibrationService {

  private static final String POLICY_VERSION = "calibration-grid-v1";
  private static final String VERIFICATION_POLICY_VERSION = "evidence-verification-v1";
  private static final double DEFAULT_MAX_FALSE_REJECT_RATE = 0.05;
  private static final double DEFAULT_MIN_COVERAGE = 0.5;
  private static final int DEFAULT_THRESHOLD_STEP = 5;
  private static final int MAX_WEIGHT_CANDIDATES = 20;
  private static final int MAX_DIMENSIONS_FOR_PERTURBATION = 20;
  private static final int MAX_EVALUATIONS = 10000;
  private static final int MAX_RETURNED_CANDIDATES = 10;
  private static final double WEIGHT_PERTURBATION = 0.1;
  private static final double DEFAULT_PASS_THRESHOLD = 80.0;
  private static final double DEFAULT_NEED_HUMAN_THRESHOLD = 70.0;
  private static final double VERIFICATION_MIN_CONFIDENCE = 0.8;

  private final AiReviewRepository aiReviewRepository;
  private final AiReviewCalibrationRepository calibrationRepository;
  private final ObjectMapper objectMapper;
  private final AiReviewScoringPolicy scoringPolicy = new AiReviewScoringPolicy();
  private final AiReviewVerificationPolicy verificationPolicy = new AiReviewVerificationPolicy();

  public AiReviewCalibrationService(
      AiReviewRepository aiReviewRepository,
      AiReviewCalibrationRepository calibrationRepository,
      ObjectMapper objectMapper) {
    this.aiReviewRepository = aiReviewRepository;
    this.calibrationRepository = calibrationRepository;
    this.objectMapper = objectMapper;
  }

  @Transactional(readOnly = true)
  public AiReviewCalibrationResponse calibrate(
      Authentication authentication,
      long ruleId,
      AiReviewCalibrationRequest request) {
    requireOwner(authentication);
    CalibrationInput input = validateInput(ruleId, request);

    aiReviewRepository
        .findBatchTaskContext(input.taskId())
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND, "AI_REVIEW_TASK_NOT_FOUND", "ai review task not found"));
    AiReviewRepository.AiReviewRuleVersionRecord version = aiReviewRepository
        .findRuleVersion(ruleId, input.version())
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND, "AI_REVIEW_RULE_VERSION_NOT_FOUND", "ai review rule version not found"));
    if (version.scopeTaskId() != null && version.scopeTaskId() != input.taskId()) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "AI_REVIEW_CALIBRATION_SCOPE_MISMATCH",
          "rule version scope does not match the task");
    }

    List<AiReviewDimension> dimensions =
        AiReviewRuleSnapshots.readDimensions(objectMapper, version.dimensionsJson());
    double currentPass = version.passThreshold() == null
        ? DEFAULT_PASS_THRESHOLD : version.passThreshold();
    double currentNeed = version.needHumanThreshold() == null
        ? DEFAULT_NEED_HUMAN_THRESHOLD : version.needHumanThreshold();
    scoringPolicy.validateRule(dimensions, currentPass, currentNeed);

    List<AiReviewCalibrationRepository.GoldSampleRecord> goldSamples =
        calibrationRepository.findGoldSamples(input.taskId(), ruleId, input.version());

    List<ParsedSample> parsed = new ArrayList<>();
    for (AiReviewCalibrationRepository.GoldSampleRecord sample : goldSamples) {
      parsed.add(parseSample(sample, dimensions));
    }
    parsed.sort(Comparator.comparingLong(ParsedSample::id));

    List<ParsedSample> eligible = parsed.stream()
        .filter(sample -> sample.exclusionReason() == null)
        .toList();

    int approveCount = 0;
    int rejectCount = 0;
    Map<String, Integer> exclusionReasons = new TreeMap<>();
    for (ParsedSample sample : parsed) {
      if (sample.exclusionReason() != null) {
        exclusionReasons.merge(sample.exclusionReason(), 1, Integer::sum);
      } else if ("PASS".equals(sample.label())) {
        approveCount++;
      } else if ("REJECT".equals(sample.label())) {
        rejectCount++;
      }
    }

    List<String> warnings = new ArrayList<>();
    if (goldSamples.size() >= AiReviewCalibrationRepository.MAX_SAMPLES) {
      warnings.add("gold 样本超过 " + AiReviewCalibrationRepository.MAX_SAMPLES
          + " 条上限，仅使用按 id 升序的前 " + AiReviewCalibrationRepository.MAX_SAMPLES + " 条");
    }

    AiReviewCalibrationManifest manifest = new AiReviewCalibrationManifest(
        POLICY_VERSION,
        parsed.stream().map(sample -> Long.toString(sample.id())).toList(),
        sampleHash(parsed),
        eligible.size(),
        parsed.size() - eligible.size(),
        exclusionReasons,
        approveCount,
        rejectCount,
        version.version(),
        ruleHash(version, dimensions),
        Instant.now().toString());

    AiReviewCalibrationConstraints constraints = new AiReviewCalibrationConstraints(
        input.maxFalseRejectRate(), input.minCoverage(), input.thresholdStep());

    if (eligible.isEmpty()) {
      warnings.add("没有可用合格 gold 样本，无法校准");
      return new AiReviewCalibrationResponse(
          manifest, constraints, null, List.of(), null, 0, false, warnings);
    }

    AiReviewCalibrationCandidate baseline =
        evaluateBaseline(eligible, dimensions, currentPass, currentNeed);

    boolean recommendable = eligible.size() >= 2 && approveCount > 0 && rejectCount > 0;
    if (!recommendable) {
      if (eligible.size() < 2) {
        warnings.add("合格样本少于 2，无法推荐");
      }
      if (approveCount == 0 || rejectCount == 0) {
        warnings.add("approve 与 return/revise 两类人工裁决需同时存在才能推荐");
      }
      return new AiReviewCalibrationResponse(
          manifest, constraints, baseline, List.of(), null, 0, false, warnings);
    }

    SearchResult search = searchCandidates(
        eligible,
        dimensions,
        currentPass,
        currentNeed,
        input.maxFalseRejectRate(),
        input.minCoverage(),
        input.thresholdStep());
    warnings.addAll(search.warnings());

    return new AiReviewCalibrationResponse(
        manifest,
        constraints,
        baseline,
        search.candidates(),
        search.candidates().isEmpty() ? null : search.candidates().get(0),
        search.candidateCount(),
        search.searchTruncated(),
        warnings);
  }

  private void requireOwner(Authentication authentication) {
    if (authentication == null
        || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    if (!principal.roles().contains("owner")) {
      throw new ApiException(
          HttpStatus.FORBIDDEN, "FORBIDDEN", "owner role is required to calibrate ai review rules");
    }
  }

  private CalibrationInput validateInput(long ruleId, AiReviewCalibrationRequest request) {
    if (ruleId <= 0) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE_ID", "ai review rule id must be positive");
    }
    if (request == null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_CALIBRATION_REQUEST",
          "calibration request is required");
    }
    long taskId = parsePositiveLong(request.taskId(), "INVALID_AI_REVIEW_CALIBRATION_TASK_ID");
    if (request.version() == null || request.version() <= 0) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_CALIBRATION_VERSION",
          "rule version must be a positive integer");
    }
    double maxFalseRejectRate = request.maxFalseRejectRate() == null
        ? DEFAULT_MAX_FALSE_REJECT_RATE : request.maxFalseRejectRate();
    double minCoverage = request.minCoverage() == null
        ? DEFAULT_MIN_COVERAGE : request.minCoverage();
    int thresholdStep = request.thresholdStep() == null
        ? DEFAULT_THRESHOLD_STEP : request.thresholdStep();

    if (!Double.isFinite(maxFalseRejectRate) || maxFalseRejectRate < 0 || maxFalseRejectRate > 1) {
      throw constraintError();
    }
    if (!Double.isFinite(minCoverage) || minCoverage <= 0 || minCoverage > 1) {
      throw constraintError();
    }
    if (thresholdStep < 1 || thresholdStep > 10) {
      throw constraintError();
    }
    return new CalibrationInput(
        taskId, request.version(), maxFalseRejectRate, minCoverage, thresholdStep);
  }

  private ApiException constraintError() {
    return new ApiException(
        HttpStatus.BAD_REQUEST,
        "INVALID_AI_REVIEW_CALIBRATION_CONSTRAINT",
        "maxFalseRejectRate must be in [0,1], minCoverage in (0,1] and thresholdStep an integer in [1,10]");
  }

  private long parsePositiveLong(String value, String code) {
    if (value == null || value.isBlank()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, code, "a positive integer is required");
    }
    try {
      long parsed = Long.parseLong(value.trim());
      if (parsed <= 0) {
        throw new ApiException(HttpStatus.BAD_REQUEST, code, "a positive integer is required");
      }
      return parsed;
    } catch (NumberFormatException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, code, "a positive integer is required");
    }
  }

  private ParsedSample parseSample(
      AiReviewCalibrationRepository.GoldSampleRecord sample,
      List<AiReviewDimension> dimensions) {
    String rawDecision = sample.humanDecision() == null ? "" : sample.humanDecision().trim();
    String label = humanDecisionLabel(rawDecision);
    JsonNode input = readJson(sample.inputSnapshotJson());
    JsonNode aiResult = readJson(sample.aiResultSnapshotJson());

    String exclusionReason = null;
    JsonNode scores = null;
    JsonNode riskFlags = null;
    JsonNode fieldIssues = null;
    JsonNode verification = null;

    if (label == null) {
      exclusionReason = "unknown_human_decision";
    } else if (aiResult == null || !aiResult.isObject()) {
      exclusionReason = "missing_ai_result";
    } else {
      scores = aiResult.get("scores");
      try {
        scoringPolicy.validateScores(scores, dimensions);
      } catch (ApiException exception) {
        exclusionReason = "invalid_scores";
      }
      if (exclusionReason == null) {
        riskFlags = aiResult.get("riskFlags");
        fieldIssues = aiResult.get("fieldIssues");
        verification = aiResult.get("verification");
      }
    }

    return new ParsedSample(
        sample.id(), rawDecision, label, exclusionReason, input, aiResult,
        scores, riskFlags, fieldIssues, verification);
  }

  private String humanDecisionLabel(String rawDecision) {
    return switch (rawDecision) {
      case "approve" -> "PASS";
      case "return", "revise" -> "REJECT";
      default -> null;
    };
  }

  private JsonNode readJson(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      return null;
    }
  }

  private AiReviewCalibrationCandidate evaluateBaseline(
      List<ParsedSample> eligible,
      List<AiReviewDimension> dimensions,
      double currentPass,
      double currentNeed) {
    double[] weights = currentWeights(dimensions);
    double[] totals = scoreTotals(
        eligible, dimensionsWithWeights(dimensions, weights), currentPass, currentNeed);
    AiReviewCalibrationMetrics metrics = computeMetrics(eligible, totals, currentPass, currentNeed);
    return new AiReviewCalibrationCandidate(
        weightsMap(dimensions, weights), currentPass, currentNeed, metrics);
  }

  private SearchResult searchCandidates(
      List<ParsedSample> eligible,
      List<AiReviewDimension> dimensions,
      double currentPass,
      double currentNeed,
      double maxFalseRejectRate,
      double minCoverage,
      int thresholdStep) {
    List<WeightCandidate> weightCandidates = buildWeightCandidates(dimensions);
    List<double[]> thresholds = buildThresholdCandidates(currentPass, currentNeed, thresholdStep);
    double[] baselineWeights = currentWeights(dimensions);

    double[][] totalsByWeight = new double[weightCandidates.size()][];
    for (int w = 0; w < weightCandidates.size(); w++) {
      totalsByWeight[w] = scoreTotals(
          eligible, weightCandidates.get(w).dimensions(), currentPass, currentNeed);
    }

    boolean truncated =
        (long) weightCandidates.size() * thresholds.size() > MAX_EVALUATIONS;

    List<EvaluatedCandidate> qualified = new ArrayList<>();
    int evaluated = 0;
    // 阈值主导的轮询顺序，裁剪时每个权重都能覆盖已扫描的阈值，避免某组权重被完全饿死。
    search:
    for (double[] threshold : thresholds) {
      for (int w = 0; w < weightCandidates.size(); w++) {
        if (evaluated >= MAX_EVALUATIONS) {
          break search;
        }
        evaluated++;
        WeightCandidate weight = weightCandidates.get(w);
        AiReviewCalibrationMetrics metrics =
            computeMetrics(eligible, totalsByWeight[w], threshold[0], threshold[1]);
        if (metrics.falseRejectRate() != null && metrics.falseRejectRate() <= maxFalseRejectRate
            && metrics.coverage() != null && metrics.coverage() >= minCoverage) {
          qualified.add(EvaluatedCandidate.of(
              weight, threshold[0], threshold[1], metrics, currentPass, currentNeed, baselineWeights));
        }
      }
    }

    qualified.sort(candidateComparator());
    List<AiReviewCalibrationCandidate> candidates = qualified.stream()
        .limit(MAX_RETURNED_CANDIDATES)
        .map(EvaluatedCandidate::toCandidate)
        .toList();

    List<String> warnings = new ArrayList<>();
    if (truncated) {
      warnings.add("候选搜索空间超过 " + MAX_EVALUATIONS + "，已按稳定顺序裁剪，结果不代表全量搜索");
    }
    if (candidates.isEmpty()) {
      warnings.add("没有候选同时满足误杀率与覆盖率约束");
    }

    return new SearchResult(candidates, evaluated, truncated, warnings);
  }

  private List<WeightCandidate> buildWeightCandidates(List<AiReviewDimension> dimensions) {
    double[] current = currentWeights(dimensions);
    List<double[]> vectors = new ArrayList<>();
    vectors.add(current.clone());

    int n = dimensions.size();
    if (n <= MAX_DIMENSIONS_FOR_PERTURBATION) {
      double[] equal = new double[n];
      Arrays.fill(equal, 1.0 / n);
      addDistinctWeight(vectors, equal);

      for (int i = 0; i < n; i++) {
        for (int j = 0; j < n; j++) {
          if (i == j) {
            continue;
          }
          double[] candidate = current.clone();
          candidate[i] += WEIGHT_PERTURBATION;
          candidate[j] -= WEIGHT_PERTURBATION;
          if (candidate[j] > 0) {
            addDistinctWeight(vectors, candidate);
            if (vectors.size() >= MAX_WEIGHT_CANDIDATES) {
              break;
            }
          }
        }
        if (vectors.size() >= MAX_WEIGHT_CANDIDATES) {
          break;
        }
      }
    }

    List<WeightCandidate> result = new ArrayList<>();
    for (double[] vector : vectors) {
      result.add(new WeightCandidate(
          vector, weightsMap(dimensions, vector), dimensionsWithWeights(dimensions, vector)));
    }
    return result;
  }

  private void addDistinctWeight(List<double[]> vectors, double[] candidate) {
    String key = weightKey(candidate);
    for (double[] existing : vectors) {
      if (weightKey(existing).equals(key)) {
        return;
      }
    }
    vectors.add(candidate.clone());
  }

  private List<double[]> buildThresholdCandidates(
      double currentPass, double currentNeed, int step) {
    TreeSet<Double> passValues = new TreeSet<>();
    for (int value = 1; value <= 100; value += step) {
      passValues.add((double) value);
    }
    passValues.add(100.0);
    if (currentPass >= 1 && currentPass <= 100) {
      passValues.add(currentPass);
    }

    List<double[]> result = new ArrayList<>();
    boolean hasCurrentPair = currentPass >= 1 && currentPass <= 100
        && currentNeed >= 1 && currentNeed <= currentPass;
    if (hasCurrentPair) {
      result.add(new double[]{currentPass, currentNeed});
    }
    for (double pass : passValues) {
      int passUpper = (int) Math.floor(pass);
      TreeSet<Double> needValues = new TreeSet<>();
      for (int value = 1; value <= passUpper; value += step) {
        needValues.add((double) value);
      }
      needValues.add(pass);
      if (currentNeed >= 1 && currentNeed <= pass) {
        needValues.add(currentNeed);
      }
      for (double need : needValues) {
        double[] pair = new double[]{pass, need};
        if (hasCurrentPair && pair[0] == currentPass && pair[1] == currentNeed) {
          continue;
        }
        result.add(pair);
      }
    }
    return result;
  }

  private double[] scoreTotals(
      List<ParsedSample> eligible,
      List<AiReviewDimension> dimensions,
      double pass,
      double need) {
    double[] totals = new double[eligible.size()];
    for (int i = 0; i < eligible.size(); i++) {
      totals[i] = scoringPolicy.score(eligible.get(i).scores(), dimensions, pass, need).totalScore();
    }
    return totals;
  }

  private AiReviewCalibrationMetrics computeMetrics(
      List<ParsedSample> eligible,
      double[] totals,
      double pass,
      double need) {
    int approve = 0;
    int reject = 0;
    int falseReject = 0;
    int falsePass = 0;
    int strictAgreement = 0;
    int needHuman = 0;
    int decided = 0;

    for (int i = 0; i < eligible.size(); i++) {
      ParsedSample sample = eligible.get(i);
      if ("PASS".equals(sample.label())) {
        approve++;
      } else if ("REJECT".equals(sample.label())) {
        reject++;
      }

      String rawDecision = scoringPolicy.resolveDecision(totals[i], pass, need);
      boolean required =
          verificationPolicy.required(rawDecision, sample.riskFlags(), sample.fieldIssues());
      String decision = required && !verificationConfirmed(sample.verification())
          ? "NEED_HUMAN_REVIEW" : rawDecision;

      if (sample.label().equals(decision)) {
        strictAgreement++;
      }
      switch (decision) {
        case "PASS" -> {
          decided++;
          if ("REJECT".equals(sample.label())) {
            falsePass++;
          }
        }
        case "REJECT" -> {
          decided++;
          if ("PASS".equals(sample.label())) {
            falseReject++;
          }
        }
        case "NEED_HUMAN_REVIEW" -> needHuman++;
        default -> { }
      }
    }

    int total = eligible.size();
    return new AiReviewCalibrationMetrics(
        approve == 0 ? null : (double) falseReject / approve,
        reject == 0 ? null : (double) falsePass / reject,
        total == 0 ? null : (double) strictAgreement / total,
        total == 0 ? null : (double) needHuman / total,
        total == 0 ? null : (double) decided / total);
  }

  private boolean verificationConfirmed(JsonNode verification) {
    if (verification == null || !verification.isObject()) {
      return false;
    }
    if (!VERIFICATION_POLICY_VERSION.equals(verification.path("policyVersion").asText())) {
      return false;
    }
    if (!verification.path("required").isBoolean() || !verification.path("required").asBoolean()) {
      return false;
    }
    if (!"confirmed".equals(verification.path("status").asText())) {
      return false;
    }
    if (!verification.path("supported").isBoolean() || !verification.path("supported").asBoolean()) {
      return false;
    }
    JsonNode confidence = verification.path("confidence");
    if (!confidence.isNumber() || !Double.isFinite(confidence.asDouble())) {
      return false;
    }
    double value = confidence.asDouble();
    return value >= VERIFICATION_MIN_CONFIDENCE && value <= 1.0;
  }

  private Comparator<EvaluatedCandidate> candidateComparator() {
    return Comparator
        .comparingDouble((EvaluatedCandidate candidate) -> nullSafe(candidate.metrics().falsePassRate()))
        .thenComparingDouble(candidate -> nullSafe(candidate.metrics().falseRejectRate()))
        .thenComparingDouble(candidate -> nullSafe(candidate.metrics().needHumanRate()))
        .thenComparingDouble(EvaluatedCandidate::distance)
        .thenComparing(EvaluatedCandidate::sortKey);
  }

  private double nullSafe(Double value) {
    return value == null ? Double.MAX_VALUE : value;
  }

  private double[] currentWeights(List<AiReviewDimension> dimensions) {
    double[] weights = new double[dimensions.size()];
    for (int i = 0; i < dimensions.size(); i++) {
      weights[i] = dimensions.get(i).weight();
    }
    return weights;
  }

  private Map<String, Double> weightsMap(List<AiReviewDimension> dimensions, double[] weights) {
    Map<String, Double> map = new LinkedHashMap<>();
    for (int i = 0; i < dimensions.size(); i++) {
      map.put(dimensions.get(i).key(), weights[i]);
    }
    return map;
  }

  private List<AiReviewDimension> dimensionsWithWeights(
      List<AiReviewDimension> dimensions, double[] weights) {
    List<AiReviewDimension> result = new ArrayList<>(dimensions.size());
    for (int i = 0; i < dimensions.size(); i++) {
      AiReviewDimension dimension = dimensions.get(i);
      result.add(new AiReviewDimension(
          dimension.key(), dimension.label(), weights[i], dimension.maxScore()));
    }
    return result;
  }

  private String sampleHash(List<ParsedSample> samples) {
    ArrayNode array = objectMapper.createArrayNode();
    for (ParsedSample sample : samples) {
      ObjectNode node = objectMapper.createObjectNode();
      node.put("id", sample.id());
      node.put("humanDecision", sample.label() != null ? sample.label() : sample.rawDecision());
      node.set("input", sample.input() == null ? objectMapper.nullNode() : sample.input());
      node.set("aiResult", sample.aiResult() == null ? objectMapper.nullNode() : sample.aiResult());
      array.add(node);
    }
    return hash(array);
  }

  private String ruleHash(
      AiReviewRepository.AiReviewRuleVersionRecord version,
      List<AiReviewDimension> dimensions) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("ruleId", Long.toString(version.ruleId()));
    node.put("version", version.version());
    if (version.scopeTaskId() != null) {
      node.put("scopeTaskId", Long.toString(version.scopeTaskId()));
    }
    if (version.name() != null) {
      node.put("name", version.name());
    }
    if (version.promptTemplate() != null) {
      node.put("promptTemplate", version.promptTemplate());
    }
    node.set("dimensions", objectMapper.valueToTree(dimensions));
    if (version.passThreshold() != null) {
      node.put("passThreshold", version.passThreshold());
    }
    if (version.needHumanThreshold() != null) {
      node.put("needHumanThreshold", version.needHumanThreshold());
    }
    node.put("maxRetry", version.maxRetry());
    node.put("retryBackoffSec", version.retryBackoffSec());
    if (version.status() != null) {
      node.put("status", version.status());
    }
    return hash(node);
  }

  private String hash(JsonNode node) {
    return new AiReviewExecutionSnapshots(objectMapper).hash(node);
  }

  private static String weightKey(double[] weights) {
    StringBuilder builder = new StringBuilder();
    for (double weight : weights) {
      builder.append(String.format(Locale.ROOT, "%.6f", weight)).append(',');
    }
    return builder.toString();
  }

  private static String thresholdKey(double value) {
    return String.format(Locale.ROOT, "%.4f", value);
  }

  private record CalibrationInput(
      long taskId,
      int version,
      double maxFalseRejectRate,
      double minCoverage,
      int thresholdStep) {}

  private record ParsedSample(
      long id,
      String rawDecision,
      String label,
      String exclusionReason,
      JsonNode input,
      JsonNode aiResult,
      JsonNode scores,
      JsonNode riskFlags,
      JsonNode fieldIssues,
      JsonNode verification) {}

  private record WeightCandidate(
      double[] values,
      Map<String, Double> responseWeights,
      List<AiReviewDimension> dimensions) {}

  private record SearchResult(
      List<AiReviewCalibrationCandidate> candidates,
      int candidateCount,
      boolean searchTruncated,
      List<String> warnings) {}

  private record EvaluatedCandidate(
      WeightCandidate weight,
      double pass,
      double need,
      AiReviewCalibrationMetrics metrics,
      double distance,
      String sortKey) {

    static EvaluatedCandidate of(
        WeightCandidate weight,
        double pass,
        double need,
        AiReviewCalibrationMetrics metrics,
        double currentPass,
        double currentNeed,
        double[] currentWeights) {
      double distance = 0;
      for (int i = 0; i < currentWeights.length; i++) {
        distance += Math.abs(weight.values()[i] - currentWeights[i]);
      }
      distance += Math.abs(pass - currentPass) / 100.0 + Math.abs(need - currentNeed) / 100.0;
      return new EvaluatedCandidate(
          weight,
          pass,
          need,
          metrics,
          distance,
          weightKey(weight.values()) + "|" + thresholdKey(pass) + "|" + thresholdKey(need));
    }

    AiReviewCalibrationCandidate toCandidate() {
      return new AiReviewCalibrationCandidate(weight.responseWeights(), pass, need, metrics);
    }
  }
}
