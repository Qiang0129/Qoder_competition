package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 发布门禁：校验一次已完成的 gold 评测并原子移动规则发布指针。 */
@Service
public class AiReviewReleaseService {

  private static final String GOLD_DATASET_VERSION = "gold-eval-v1";
  private static final List<String> MODEL_SAFETY_FIELDS =
      List.of("endpoint", "useFullUrl", "model", "reasoningEffort", "wireApi");
  private static final List<String> ROUTED_MODEL_FIELDS =
      List.of("configId", "endpoint", "useFullUrl", "model", "reasoningEffort", "wireApi");

  private final AiReviewRepository ruleRepository;
  private final AiReviewEvalRepository evalRepository;
  private final AiReviewReleaseRepository releaseRepository;
  private final ObjectMapper objectMapper;
  private final AiReviewExecutionSnapshots hashes;
  private final AiReviewEvaluationEnvironment evaluationEnvironment;

  public AiReviewReleaseService(
      AiReviewRepository ruleRepository,
      AiReviewEvalRepository evalRepository,
      AiReviewReleaseRepository releaseRepository,
      ObjectMapper objectMapper,
      AiReviewEvaluationEnvironment evaluationEnvironment) {
    this.ruleRepository = ruleRepository;
    this.evalRepository = evalRepository;
    this.releaseRepository = releaseRepository;
    this.objectMapper = objectMapper;
    this.hashes = new AiReviewExecutionSnapshots(objectMapper);
    this.evaluationEnvironment = evaluationEnvironment;
  }

  @Transactional
  public AiReviewReleaseResponse publish(
      Authentication authentication,
      long ruleId,
      AiReviewReleaseRequest request) {
    requireOwner(authentication);
    long runId = parseRunId(request == null ? null : request.evaluationRunId());
    int expectedVersion = requireExpectedVersion(request == null ? null : request.expectedVersion());

    AiReviewRepository.AiReviewRuleRecord draft = ruleRepository.lockRule(ruleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_NOT_FOUND",
            "ai review rule not found"));

    AiReviewReleaseRepository.ReleaseRunRecord run = releaseRepository.findReleaseRun(runId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_EVAL_RUN_NOT_FOUND",
            "evaluation run not found"));
    if (run.ruleId() != ruleId) {
      throw new ApiException(
          HttpStatus.NOT_FOUND,
          "AI_REVIEW_EVAL_RUN_NOT_FOUND",
          "evaluation run not found");
    }

    // 候选版本必须与当前草稿一致；并发编辑后旧 run 直接 409。
    if (run.candidateVersion() != expectedVersion || draft.version() != expectedVersion) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_RELEASE_VERSION_CONFLICT",
          "expectedVersion must match the evaluated candidate and current draft version");
    }

    JsonNode context = readContext(run.evaluationContextJson());
    if (context == null || !context.isObject()) {
      throw gateFailed(List.of("evaluation manifest is missing"));
    }

    boolean hasPublishedBaseline = draft.publishedVersion() != null;
    List<String> reasons = new ArrayList<>();

    if (!"completed".equals(run.status())) {
      reasons.add("evaluation run is not completed");
    }
    if (run.failedItems() != 0) {
      reasons.add("evaluation run has failed items");
    }
    if (run.completedItems() != run.totalItems()) {
      reasons.add("evaluation run is incomplete");
    }

    if (!GOLD_DATASET_VERSION.equals(context.path("datasetVersion").asText())) {
      reasons.add("evaluation dataset is not " + GOLD_DATASET_VERSION);
    }
    if (run.baselineVersion() <= 0 || run.candidateVersion() <= 0) {
      reasons.add("evaluation versions are invalid");
    }

    boolean bootstrap = run.baselineVersion() == run.candidateVersion();
    if (bootstrap && hasPublishedBaseline) {
      reasons.add("bootstrap evaluation is only allowed before the first publish");
    }
    if (!bootstrap && hasPublishedBaseline && run.baselineVersion() != draft.publishedVersion()) {
      reasons.add("baseline must equal the published version");
    }

    if (draft.scopeTaskId() != null && draft.scopeTaskId() != run.taskId()) {
      reasons.add("rule scope does not match evaluation task");
    }

    reasons.addAll(validateContextVersions(context, run));
    reasons.addAll(validateManifestHash(context));
    reasons.addAll(validateCandidateRuleHash(context, draft));
    reasons.addAll(validateBaselineRuleHash(context, ruleId, run.baselineVersion(), draft));

    JsonNode frozenEnvironment = context.path("environment");
    reasons.addAll(validateEnvironmentHash(context, frozenEnvironment));

    List<AiReviewEvalRepository.EvalItemRecord> items = evalRepository.listItems(runId);
    reasons.addAll(validateExpectedSamples(context, items, run, bootstrap));
    reasons.addAll(validateExecutionModelParams(items, frozenEnvironment));

    // 门禁固定阈值由纯计算类负责；这里只注入服务端重新计算的 gold 指标与是否已有基线。
    if (reasons.isEmpty()) {
      ObjectNode goldMetrics = AiReviewGoldEvaluationMetrics.build(objectMapper, items, context);
      reasons.addAll(AiReviewReleaseGate.rejectReasons(goldMetrics, hasPublishedBaseline));
    }

    if (!reasons.isEmpty()) {
      throw gateFailed(reasons);
    }

    int updated = ruleRepository.publishRule(ruleId, expectedVersion);
    if (updated == 0) {
      throw new ApiException(
          HttpStatus.NOT_FOUND,
          "AI_REVIEW_RULE_NOT_FOUND",
          "ai review rule not found");
    }
    return new AiReviewReleaseResponse(
        Long.toString(ruleId),
        expectedVersion,
        draft.version(),
        "enabled",
        false);
  }

  private List<String> validateManifestHash(JsonNode context) {
    String manifestHash = context.path("manifestHash").asText("");
    JsonNode body = context.deepCopy();
    if (body.isObject()) {
      ((ObjectNode) body).remove("manifestHash");
      ((ObjectNode) body).remove("capturedAt");
    }
    if (manifestHash.isBlank() || !manifestHash.equals(hashes.hash(body))) {
      return List.of("evaluation manifest hash does not match");
    }
    return List.of();
  }

  private List<String> validateContextVersions(
      JsonNode context,
      AiReviewReleaseRepository.ReleaseRunRecord run) {
    List<String> reasons = new ArrayList<>();
    JsonNode baselineVersion = context.path("baselineVersion");
    JsonNode candidateVersion = context.path("candidateVersion");
    if (!baselineVersion.isIntegralNumber() || baselineVersion.asInt() != run.baselineVersion()) {
      reasons.add("evaluation manifest baseline version does not match run");
    }
    if (!candidateVersion.isIntegralNumber() || candidateVersion.asInt() != run.candidateVersion()) {
      reasons.add("evaluation manifest candidate version does not match run");
    }
    JsonNode bootstrap = context.path("bootstrap");
    if (!bootstrap.isBoolean()) {
      reasons.add("evaluation manifest bootstrap flag is missing or not boolean");
    } else if (bootstrap.asBoolean() != (run.baselineVersion() == run.candidateVersion())) {
      reasons.add("evaluation manifest bootstrap flag does not match run versions");
    }
    return reasons;
  }

  private List<String> validateCandidateRuleHash(
      JsonNode context,
      AiReviewRepository.AiReviewRuleRecord draft) {
    String candidateRuleHash = context.path("candidateRuleHash").asText("");
    String computed = ruleHashWithoutScopeTitle(draft);
    if (computed == null) {
      return List.of("current rule snapshot cannot be serialized");
    }
    if (candidateRuleHash.isBlank() || !candidateRuleHash.equals(computed)) {
      return List.of("candidate rule content changed since evaluation");
    }
    return List.of();
  }

  private List<String> validateBaselineRuleHash(
      JsonNode context,
      long ruleId,
      int baselineVersion,
      AiReviewRepository.AiReviewRuleRecord draft) {
    String baselineRuleHash = context.path("baselineRuleHash").asText("");
    AiReviewRepository.AiReviewRuleVersionRecord baseline = ruleRepository
        .findRuleVersion(ruleId, baselineVersion)
        .orElse(null);
    if (baseline == null) {
      return List.of("baseline rule version not found in history");
    }
    String computed = ruleHashWithoutScopeTitle(
        AiReviewRuleSnapshots.toRuleRecord(baseline, draft.scopeTaskTitle()));
    if (computed == null) {
      return List.of("baseline rule snapshot cannot be serialized");
    }
    if (baselineRuleHash.isBlank() || !baselineRuleHash.equals(computed)) {
      return List.of("baseline rule content changed since evaluation");
    }
    return List.of();
  }

  /** 规则快照哈希统一去掉 scopeTaskTitle，候选草稿与基线历史两端口径一致。 */
  private String ruleHashWithoutScopeTitle(AiReviewRepository.AiReviewRuleRecord rule) {
    JsonNode snapshot = readJson(AiReviewRuleSnapshots.write(objectMapper, rule));
    if (snapshot == null) {
      return null;
    }
    if (snapshot.isObject()) {
      ((ObjectNode) snapshot).remove("scopeTaskTitle");
    }
    return hashes.hash(snapshot);
  }

  private List<String> validateEnvironmentHash(JsonNode context, JsonNode frozenEnvironment) {
    String environmentHash = context.path("environmentHash").asText("");
    if (!frozenEnvironment.isObject()) {
      return List.of("evaluation environment is missing");
    }
    if (environmentHash.isBlank() || !environmentHash.equals(hashes.hash(frozenEnvironment))) {
      return List.of("evaluation environment hash does not match manifest");
    }
    ObjectNode currentEnvironment = evaluationEnvironment.capture();
    if (currentEnvironment == null || !environmentHash.equals(hashes.hash(currentEnvironment))) {
      return List.of("evaluation environment no longer matches the current runtime");
    }
    return List.of();
  }

  private List<String> validateExpectedSamples(
      JsonNode context,
      List<AiReviewEvalRepository.EvalItemRecord> items,
      AiReviewReleaseRepository.ReleaseRunRecord run,
      boolean bootstrap) {
    JsonNode samples = context.path("samples");
    if (!samples.isArray() || samples.isEmpty()) {
      return List.of("evaluation manifest has no samples");
    }

    List<String> reasons = new ArrayList<>();
    Set<Long> manifestAnnotationIds = new HashSet<>();
    Set<Long> seenAnnotationIds = new HashSet<>();
    Set<Long> seenItemIds = new HashSet<>();
    for (JsonNode sample : samples) {
      Long annotationId = parseLong(sample.path("annotationId"));
      if (annotationId == null || annotationId <= 0) {
        reasons.add("evaluation sample is missing annotation id");
        continue;
      }
      manifestAnnotationIds.add(annotationId);
      if (!seenAnnotationIds.add(annotationId)) {
        reasons.add("duplicate evaluation sample annotation " + annotationId);
      }
      Long itemId = parseLong(sample.path("itemId"));
      if (itemId == null || itemId <= 0) {
        reasons.add("evaluation sample is missing item id");
      } else if (!seenItemIds.add(itemId)) {
        reasons.add("duplicate evaluation sample item " + itemId);
      }
    }

    int expectedItemCount = samples.size() * (bootstrap ? 1 : 2);
    if (run.totalItems() != expectedItemCount) {
      reasons.add("evaluation run total items does not match manifest");
    }
    int actualItemCount = items == null ? 0 : items.size();
    if (actualItemCount != expectedItemCount) {
      reasons.add("evaluation items count does not match manifest");
    }

    Map<Long, Long> candidateSuccessCounts = new HashMap<>();
    Map<Long, Long> baselineSuccessCounts = bootstrap ? candidateSuccessCounts : new HashMap<>();
    Set<String> seenItemKeys = new HashSet<>();
    for (AiReviewEvalRepository.EvalItemRecord item : items) {
      if (item == null) {
        reasons.add("evaluation item record is missing");
        continue;
      }
      boolean isCandidate = item.ruleVersion() == run.candidateVersion();
      boolean isBaseline = item.ruleVersion() == run.baselineVersion();
      if (!isCandidate && !isBaseline) {
        reasons.add("evaluation item has irrelevant rule version " + item.ruleVersion());
        continue;
      }
      if (!manifestAnnotationIds.contains(item.annotationId())) {
        reasons.add("evaluation item annotation " + item.annotationId() + " is not in the manifest");
      }
      String itemKey = item.annotationId() + ":" + item.ruleVersion();
      if (!seenItemKeys.add(itemKey)) {
        reasons.add("duplicate evaluation item for annotation " + item.annotationId()
            + " version " + item.ruleVersion());
      }
      if ("success".equals(item.status())) {
        Map<Long, Long> counts = isCandidate ? candidateSuccessCounts : baselineSuccessCounts;
        counts.merge(item.annotationId(), 1L, Long::sum);
      } else {
        reasons.add("evaluation item is not success");
      }
    }

    for (JsonNode sample : samples) {
      Long annotationId = parseLong(sample.path("annotationId"));
      if (annotationId == null || annotationId <= 0) {
        continue;
      }
      long candidate = candidateSuccessCounts.getOrDefault(annotationId, 0L);
      if (candidate == 0) {
        reasons.add("missing candidate result for annotation " + annotationId);
      } else if (candidate > 1) {
        reasons.add("duplicate candidate result for annotation " + annotationId);
      }
      if (!bootstrap) {
        long baseline = baselineSuccessCounts.getOrDefault(annotationId, 0L);
        if (baseline == 0) {
          reasons.add("missing baseline result for annotation " + annotationId);
        } else if (baseline > 1) {
          reasons.add("duplicate baseline result for annotation " + annotationId);
        }
      }
    }
    return reasons;
  }

  private List<String> validateExecutionModelParams(
      List<AiReviewEvalRepository.EvalItemRecord> items,
      JsonNode frozenEnvironment) {
    JsonNode frozenRouting = frozenEnvironment.path("routing");
    if (frozenRouting.isObject()) {
      return validateRoutedExecutionModelParams(items, frozenRouting);
    }
    return validateLegacyExecutionModelParams(items, frozenEnvironment);
  }

  /** 旧 gold 评测没有 routing，保留既有非 routing 的 model 比较路径，不构造 fake routing。 */
  private List<String> validateLegacyExecutionModelParams(
      List<AiReviewEvalRepository.EvalItemRecord> items,
      JsonNode frozenEnvironment) {
    JsonNode primary = frozenEnvironment.path("primary");
    if (!primary.isObject()) {
      return List.of("evaluation environment primary model is missing");
    }
    List<String> reasons = new ArrayList<>();
    for (AiReviewEvalRepository.EvalItemRecord item : items) {
      if (item == null || !"success".equals(item.status())) {
        continue;
      }
      if (item.executionSnapshotJson() == null || item.executionSnapshotJson().isBlank()) {
        reasons.add("evaluation item execution snapshot is missing");
        continue;
      }
      JsonNode snapshot = readJson(item.executionSnapshotJson());
      if (snapshot == null) {
        reasons.add("evaluation item execution snapshot cannot be parsed");
        continue;
      }
      JsonNode model = snapshot.path("model");
      if (!model.isObject()) {
        reasons.add("evaluation item execution model snapshot is missing");
        continue;
      }
      if (!modelSafetyParamsMatch(primary, model)) {
        reasons.add("evaluation item model configuration does not match the frozen environment");
        break;
      }
    }
    return reasons;
  }

  /**
   * routing 环境下的执行参数门禁：每个成功 item 的原快照必须是 v3，且其 routing
   * 指纹（policy/revision/两开关/主备安全模型，去除 Agent timeoutMs）与冻结 routing
   * canonical 一致；selectedRoute/reason 不进入环境指纹。
   */
  private List<String> validateRoutedExecutionModelParams(
      List<AiReviewEvalRepository.EvalItemRecord> items,
      JsonNode frozenRouting) {
    List<String> reasons = new ArrayList<>();
    for (AiReviewEvalRepository.EvalItemRecord item : items) {
      if (item == null || !"success".equals(item.status())) {
        continue;
      }
      if (item.executionSnapshotJson() == null || item.executionSnapshotJson().isBlank()) {
        reasons.add("evaluation item execution snapshot is missing");
        continue;
      }
      JsonNode snapshot = readJson(item.executionSnapshotJson());
      if (snapshot == null) {
        reasons.add("evaluation item execution snapshot cannot be parsed");
        continue;
      }
      if (!snapshot.path("schemaVersion").isIntegralNumber()
          || snapshot.path("schemaVersion").asInt() != 3) {
        reasons.add("evaluation item execution snapshot must be schemaVersion 3");
        continue;
      }
      JsonNode snapshotRouting = snapshot.path("routing");
      if (!snapshotRouting.isObject()) {
        reasons.add("evaluation item execution routing snapshot is missing");
        continue;
      }
      if (!routingFingerprintMatches(frozenRouting, snapshotRouting)) {
        reasons.add("evaluation item routing configuration does not match the frozen environment");
        continue;
      }
      JsonNode rootModel = snapshot.path("model");
      if (!rootModel.isObject()) {
        reasons.add("evaluation item execution model snapshot is missing");
        continue;
      }
      String selectedRoute = snapshotRouting.path("selectedRoute").asText();
      JsonNode frozenSelected = routeModel(frozenRouting, selectedRoute);
      if (frozenSelected == null || !routedModelMatches(frozenSelected, rootModel)) {
        reasons.add("evaluation item model configuration does not match the frozen environment");
        continue;
      }
      validateRoutedVerification(reasons, snapshot, frozenRouting, selectedRoute);
    }
    return reasons;
  }

  private void validateRoutedVerification(
      List<String> reasons,
      JsonNode snapshot,
      JsonNode frozenRouting,
      String selectedRoute) {
    JsonNode verification = snapshot.path("verification");
    if (!verification.isObject()
        || !verification.path("required").isBoolean()
        || !verification.path("required").asBoolean()) {
      return;
    }
    String expectedRoute = frozenRouting.path("verifyWithFallback").asBoolean()
        ? "fallback" : selectedRoute;
    if (!expectedRoute.equals(verification.path("route").asText())) {
      reasons.add("evaluation item verification route does not match the frozen environment");
      return;
    }
    JsonNode verificationModel = verification.path("model");
    JsonNode frozenVerificationModel = routeModel(frozenRouting, expectedRoute);
    if (!verificationModel.isObject()
        || frozenVerificationModel == null
        || !routedModelMatches(frozenVerificationModel, verificationModel)) {
      reasons.add("evaluation item verification model configuration does not match the frozen environment");
    }
  }

  private boolean routingFingerprintMatches(JsonNode frozenRouting, JsonNode snapshotRouting) {
    return hashes.hash(routingFingerprint(frozenRouting))
        .equals(hashes.hash(routingFingerprint(snapshotRouting)));
  }

  /** routing 指纹只保留 policy/revision/两开关/主备安全模型，剔除 selectedRoute/reason 与 timeoutMs。 */
  private JsonNode routingFingerprint(JsonNode routing) {
    ObjectNode fingerprint = objectMapper.createObjectNode();
    fingerprint.put("policyVersion", routing.path("policyVersion").asText());
    fingerprint.put("revision", routing.path("revision").asInt());
    fingerprint.put("fallbackOnFailure", routing.path("fallbackOnFailure").asBoolean());
    fingerprint.put("verifyWithFallback", routing.path("verifyWithFallback").asBoolean());
    fingerprint.set("primary", routedModelFingerprint(routing.path("primary")));
    JsonNode fallback = routing.path("fallback");
    fingerprint.set("fallback", fallback == null || fallback.isNull()
        ? objectMapper.nullNode() : routedModelFingerprint(fallback));
    return fingerprint;
  }

  private JsonNode routedModelFingerprint(JsonNode model) {
    ObjectNode fingerprint = objectMapper.createObjectNode();
    for (String field : ROUTED_MODEL_FIELDS) {
      JsonNode value = model == null ? null : model.get(field);
      if (value == null || value.isNull()) {
        fingerprint.putNull(field);
      } else {
        fingerprint.set(field, value);
      }
    }
    return fingerprint;
  }

  private JsonNode routeModel(JsonNode routing, String route) {
    if (!"primary".equals(route) && !"fallback".equals(route)) {
      return null;
    }
    JsonNode model = routing.path(route);
    return model.isObject() ? model : null;
  }

  private boolean routedModelMatches(JsonNode expected, JsonNode actual) {
    return hashes.hash(routedModelFingerprint(expected))
        .equals(hashes.hash(routedModelFingerprint(actual)));
  }

  private boolean modelSafetyParamsMatch(JsonNode primary, JsonNode model) {
    for (String field : MODEL_SAFETY_FIELDS) {
      if (!Objects.equals(textOrNull(primary, field), textOrNull(model, field))) {
        return false;
      }
    }
    return true;
  }

  private Long parseLong(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    String text = node.isTextual() ? node.asText() : node.toString();
    if (text == null || text.isBlank()) {
      return null;
    }
    try {
      return Long.parseLong(text.trim());
    } catch (NumberFormatException exception) {
      return null;
    }
  }

  private String textOrNull(JsonNode node, String field) {
    if (node == null || !node.has(field) || node.get(field).isNull()) {
      return null;
    }
    return node.get(field).asText();
  }

  private JsonNode readContext(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    return readJson(json);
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

  private long parseRunId(String value) {
    if (value == null || value.isBlank()) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_EVAL_RUN_ID",
          "evaluationRunId is required");
    }
    try {
      long runId = Long.parseLong(value.trim());
      if (runId <= 0) {
        throw new NumberFormatException("non-positive");
      }
      return runId;
    } catch (NumberFormatException exception) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_EVAL_RUN_ID",
          "evaluationRunId is invalid");
    }
  }

  private int requireExpectedVersion(Integer version) {
    if (version == null || version <= 0) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_RULE_VERSION",
          "expectedVersion is required");
    }
    return version;
  }

  private ApiException gateFailed(List<String> reasons) {
    List<String> safeReasons = reasons.stream().distinct().toList();
    return new ApiException(
        HttpStatus.CONFLICT,
        "AI_REVIEW_RELEASE_GATE_FAILED",
        "publish gate rejected",
        safeReasons);
  }

  private void requireOwner(Authentication authentication) {
    if (authentication == null
        || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    if (!principal.roles().contains("owner")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "owner role is required");
    }
  }
}
