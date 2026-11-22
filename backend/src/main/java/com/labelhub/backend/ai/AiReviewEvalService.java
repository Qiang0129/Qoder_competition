package com.labelhub.backend.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 离线 A/B 评估的创建、进度和结果查询；执行由 AiReviewEvalExecutor 异步完成。 */
@Service
public class AiReviewEvalService {

  private static final int DEFAULT_SAMPLE_LIMIT = 20;
  private static final int MAX_SAMPLE_LIMIT = 50;
  private static final int MAX_GOLD_SAMPLES = 50;
  private static final String DATASET_LIVE = "live";
  private static final String DATASET_GOLD = "gold";
  private static final String GOLD_DATASET_VERSION = "gold-eval-v1";
  private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

  private final AiReviewEvalRepository evalRepository;
  private final AiReviewRepository aiReviewRepository;
  private final AiReviewEvalExecutor evalExecutor;
  private final AiReviewFewShotRetriever fewShotRetriever;
  private final ObjectMapper objectMapper;
  private final AiReviewEvaluationEnvironment evaluationEnvironment;

  public AiReviewEvalService(
      AiReviewEvalRepository evalRepository,
      AiReviewRepository aiReviewRepository,
      AiReviewEvalExecutor evalExecutor,
      AiReviewFewShotRetriever fewShotRetriever,
      ObjectMapper objectMapper,
      AiReviewEvaluationEnvironment evaluationEnvironment) {
    this.evalRepository = evalRepository;
    this.aiReviewRepository = aiReviewRepository;
    this.evalExecutor = evalExecutor;
    this.fewShotRetriever = fewShotRetriever;
    this.objectMapper = objectMapper;
    this.evaluationEnvironment = evaluationEnvironment;
  }

  @Transactional
  public AiReviewEvalRunResponse createEvaluation(
      Authentication authentication,
      long ruleId,
      AiReviewEvalCreateRequest request) {
    AuthenticatedUser operator = requireOwner(authentication);
    int baselineVersion = requireVersion(request == null ? null : request.baselineVersion());
    int candidateVersion = requireVersion(request == null ? null : request.candidateVersion());
    String dataset = normalizeDataset(request == null ? null : request.dataset());
    if (!DATASET_GOLD.equals(dataset) && baselineVersion == candidateVersion) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_EVAL_VERSIONS",
          "baseline and candidate versions must be different");
    }

    long taskId = parseTaskId(request == null ? null : request.taskId());
    aiReviewRepository.findBatchTaskContext(taskId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_EVAL_TASK_NOT_FOUND",
            "evaluation task not found"));
    if (DATASET_GOLD.equals(dataset)) {
      return createGoldEvaluation(operator, ruleId, baselineVersion, candidateVersion, taskId, request);
    }

    requireRuleVersion(ruleId, baselineVersion);
    requireRuleVersion(ruleId, candidateVersion);
    int sampleLimit = normalizeSampleLimit(request == null ? null : request.sampleLimit());
    List<AiReviewEvalRepository.EvalSampleRecord> samples =
        evalRepository.listSamples(taskId, sampleLimit);
    if (samples.isEmpty()) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_EVAL_NO_SAMPLES",
          "no eligible annotations for evaluation");
    }

    int totalItems = samples.size() * 2;
    long runId = evalRepository.createRun(
        ruleId,
        baselineVersion,
        candidateVersion,
        taskId,
        sampleLimit,
        totalItems,
        operator.id());
    // 创建事务内排除待评估整批 itemIds，避免 A/B 样本互相进入 few-shot 示例。
    Set<Long> excludedItemIds = samples.stream()
        .map(AiReviewEvalRepository.EvalSampleRecord::itemId)
        .collect(Collectors.toSet());
    for (AiReviewEvalRepository.EvalSampleRecord sample : samples) {
      AiReviewRepository.PreviewSampleRecord preview = aiReviewRepository
          .findPreviewSample(sample.annotationId())
          .orElseThrow(() -> new IllegalStateException("eval sample input is unavailable"));
      // 对每条 annotation 用当前 input 检索一次，baseline/candidate 两条 item 共用同一冻结上下文。
      String contextSnapshotJson = writeJson(fewShotRetriever.retrieve(
          preview.taskId(),
          excludedItemIds,
          readJsonOrNull(preview.rawPayloadJson()),
          readJsonOrNull(preview.answerJson()),
          readJsonOrNull(preview.schemaSnapshotJson())));
      evalRepository.createItem(
          runId, sample.annotationId(), ruleId, baselineVersion, contextSnapshotJson);
      evalRepository.createItem(
          runId, sample.annotationId(), ruleId, candidateVersion, contextSnapshotJson);
    }
    submitAfterCommit(runId);
    return toRunResponse(evalRepository.findRun(runId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.INTERNAL_SERVER_ERROR,
            "AI_REVIEW_EVAL_RUN_NOT_FOUND",
            "evaluation run was not created")), null);
  }

  private AiReviewEvalRunResponse createGoldEvaluation(
      AuthenticatedUser operator,
      long ruleId,
      int baselineVersion,
      int candidateVersion,
      long taskId,
      AiReviewEvalCreateRequest request) {
    boolean bootstrap = baselineVersion == candidateVersion;
    if (bootstrap && evalRepository.findRulePublishedVersion(ruleId) != null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_EVAL_VERSIONS",
          "baseline and candidate versions must be different once the rule is published");
    }
    AiReviewRepository.AiReviewRuleVersionRecord baseline = requireRuleVersion(ruleId, baselineVersion);
    AiReviewRepository.AiReviewRuleVersionRecord candidate = requireRuleVersion(ruleId, candidateVersion);
    requireGoldScope(taskId, baseline);
    requireGoldScope(taskId, candidate);

    aiReviewRepository.findOptimization(ruleId, candidateVersion).ifPresent(optimization -> {
      if (optimization.taskId() != taskId || optimization.baselineVersion() != baselineVersion) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "AI_REVIEW_OPTIMIZATION_EVALUATION_MISMATCH",
            "请选择本次优化对应的任务和基线版本");
      }
    });
    Set<Long> optimizationItemIds = Set.copyOf(
        aiReviewRepository.listOptimizationItemIds(ruleId, Math.max(baselineVersion, candidateVersion)));
    List<AiReviewEvalRepository.GoldSampleRecord> samples =
        resolveGoldSamples(taskId, request == null ? null : request.sampleIds(), optimizationItemIds);
    if (samples.isEmpty()) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_EVAL_NO_SAMPLES",
          "no gold samples available for evaluation");
    }

    Set<Long> excludedItemIds = samples.stream()
        .map(AiReviewEvalRepository.GoldSampleRecord::itemId)
        .collect(Collectors.toSet());

    String taskTitle = null;
    ArrayNode sampleNodes = objectMapper.createArrayNode();
    Map<Long, String> itemContexts = new LinkedHashMap<>();
    for (AiReviewEvalRepository.GoldSampleRecord sample : samples) {
      JsonNode frozenInput = frozenInput(sample);
      if (taskTitle == null) {
        taskTitle = frozenInput.path("taskTitle").asText("");
      }
      String expectedDecision = normalizeExpectedDecision(sample.humanDecision());
      JsonNode scores = expectedScores(sample);
      JsonNode fieldPaths = expectedFieldPaths(sample, frozenInput);

      // 只按冻结 input 检索一次，基线/候选两条 item 共用同一冻结上下文；绝不查询当前答案。
      JsonNode sampleContext = fewShotRetriever.retrieve(
          taskId,
          excludedItemIds,
          nullableChild(frozenInput, "rawPayload"),
          nullableChild(frozenInput, "answerJson"),
          nullableChild(frozenInput, "schemaSnapshot"));
      String contextSnapshotJson = writeJson(sampleContext);

      ObjectNode node = objectMapper.createObjectNode();
      node.put("sampleId", Long.toString(sample.sampleId()));
      node.put("annotationId", Long.toString(sample.annotationId()));
      node.put("itemId", Long.toString(sample.itemId()));
      node.set("input", frozenInput);
      node.put("humanDecision", sample.humanDecision());
      node.put("expectedDecision", expectedDecision);
      if (scores == null) {
        node.putNull("expectedScores");
      } else {
        node.set("expectedScores", scores);
      }
      if (fieldPaths == null) {
        node.putNull("expectedFieldPaths");
      } else {
        node.set("expectedFieldPaths", fieldPaths);
      }
      node.set("context", sampleContext);
      sampleNodes.add(node);
      itemContexts.put(sample.itemId(), contextSnapshotJson);
    }

    ObjectNode environment = evaluationEnvironment.capture();
    String environmentHash = new AiReviewExecutionSnapshots(objectMapper).hash(environment);
    String baselineRuleHash = ruleHash(baseline, taskTitle);
    String candidateRuleHash = ruleHash(candidate, taskTitle);

    ObjectNode context = objectMapper.createObjectNode();
    context.put("datasetVersion", GOLD_DATASET_VERSION);
    context.put("bootstrap", bootstrap);
    context.put("baselineVersion", baselineVersion);
    context.put("candidateVersion", candidateVersion);
    context.set("samples", sampleNodes);
    context.put("baselineRuleHash", baselineRuleHash);
    context.put("candidateRuleHash", candidateRuleHash);
    context.set("environment", environment);
    context.put("environmentHash", environmentHash);
    String manifestHash = new AiReviewExecutionSnapshots(objectMapper).hash(context);
    context.put("manifestHash", manifestHash);
    context.put("capturedAt", Instant.now().toString());
    String contextJson = writeJson(context);

    int totalItems = samples.size() * (bootstrap ? 1 : 2);
    long runId = evalRepository.createRun(
        ruleId,
        baselineVersion,
        candidateVersion,
        taskId,
        samples.size(),
        totalItems,
        operator.id());
    evalRepository.writeEvaluationContext(runId, contextJson);
    for (AiReviewEvalRepository.GoldSampleRecord sample : samples) {
      String contextSnapshotJson = itemContexts.get(sample.itemId());
      if (bootstrap) {
        evalRepository.createItem(
            runId, sample.annotationId(), ruleId, candidateVersion, contextSnapshotJson);
      } else {
        evalRepository.createItem(
            runId, sample.annotationId(), ruleId, baselineVersion, contextSnapshotJson);
        evalRepository.createItem(
            runId, sample.annotationId(), ruleId, candidateVersion, contextSnapshotJson);
      }
    }
    submitAfterCommit(runId);
    return toRunResponse(evalRepository.findRun(runId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.INTERNAL_SERVER_ERROR,
            "AI_REVIEW_EVAL_RUN_NOT_FOUND",
            "evaluation run was not created")), context);
  }

  public AiReviewEvalDetailResponse getEvaluation(
      Authentication authentication,
      long ruleId,
      long runId) {
    requireOwner(authentication);
    AiReviewEvalRepository.EvalRunRecord run = evalRepository.findRun(runId)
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
    JsonNode context = readContext(runId);
    Map<Long, String> humanDecisions = isGoldContext(context)
        ? frozenHumanDecisions(context)
        : evalRepository.findLatestHumanDecisions(runId);
    List<AiReviewEvalItemResponse> items = evalRepository.listItems(runId).stream()
        .map(item -> toItemResponse(item, humanDecisions.get(item.annotationId())))
        .toList();
    return new AiReviewEvalDetailResponse(toRunResponse(run, context), items);
  }

  private void submitAfterCommit(long runId) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
      evalExecutor.submit(runId);
      return;
    }
    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
      @Override
      public void afterCommit() {
        evalExecutor.submit(runId);
      }
    });
  }

  private AiReviewRepository.AiReviewRuleVersionRecord requireRuleVersion(long ruleId, int version) {
    return aiReviewRepository.findRuleVersion(ruleId, version)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_VERSION_NOT_FOUND",
            "ai review rule version not found"));
  }

  private void requireGoldScope(long taskId, AiReviewRepository.AiReviewRuleVersionRecord version) {
    // 全局规则（scopeTaskId=null）允许评测任意任务；只有显式指定且不匹配才拒绝。
    if (version.scopeTaskId() != null && version.scopeTaskId() != taskId) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "AI_REVIEW_EVAL_SCOPE_MISMATCH",
          "gold evaluation requires both rule versions to be scoped to the sample task");
    }
  }

  private int requireVersion(Integer version) {
    if (version == null || version <= 0) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_EVAL_VERSIONS",
          "baseline and candidate versions are required");
    }
    return version;
  }

  private long parseTaskId(String taskId) {
    if (taskId == null || taskId.isBlank()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TASK_ID", "taskId is required");
    }
    try {
      long parsed = Long.parseLong(taskId.trim());
      if (parsed <= 0) {
        throw new NumberFormatException("non-positive");
      }
      return parsed;
    } catch (NumberFormatException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TASK_ID", "invalid taskId");
    }
  }

  private int normalizeSampleLimit(Integer sampleLimit) {
    int limit = sampleLimit == null ? DEFAULT_SAMPLE_LIMIT : sampleLimit;
    if (limit < 1 || limit > MAX_SAMPLE_LIMIT) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_EVAL_SAMPLE_LIMIT",
          "sampleLimit must be between 1 and 50");
    }
    return limit;
  }

  private String normalizeDataset(String dataset) {
    if (dataset == null || dataset.isBlank()) {
      return DATASET_LIVE;
    }
    String normalized = dataset.trim().toLowerCase(Locale.ROOT);
    if (!List.of(DATASET_LIVE, DATASET_GOLD).contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_EVAL_DATASET",
          "dataset must be live or gold");
    }
    return normalized;
  }

  private List<AiReviewEvalRepository.GoldSampleRecord> resolveGoldSamples(
      long taskId, List<String> sampleIds, Set<Long> optimizationItemIds) {
    List<AiReviewEvalRepository.GoldSampleRecord> samples;
    if (sampleIds == null || sampleIds.isEmpty()) {
      // 先补足窗口，再过滤已用于本规则优化的原题。
      samples = evalRepository.listGoldSamples(taskId, MAX_GOLD_SAMPLES + optimizationItemIds.size())
          .stream()
          .filter(sample -> !optimizationItemIds.contains(sample.itemId()))
          .limit(MAX_GOLD_SAMPLES)
          .toList();
    } else {
      LinkedHashSet<Long> ids = new LinkedHashSet<>();
      for (String raw : sampleIds) {
        long id = parsePositiveLong(raw, "INVALID_AI_REVIEW_EVAL_SAMPLE_IDS");
        ids.add(id);
      }
      if (ids.size() > MAX_GOLD_SAMPLES) {
        throw new ApiException(
            HttpStatus.BAD_REQUEST,
            "INVALID_AI_REVIEW_EVAL_SAMPLE_IDS",
            "at most 50 gold samples are allowed");
      }
      samples = new ArrayList<>();
      for (long id : ids) {
        samples.add(evalRepository.findGoldSample(id, taskId)
            .orElseThrow(() -> new ApiException(
                HttpStatus.NOT_FOUND,
                "AI_REVIEW_GOLD_SAMPLE_NOT_FOUND",
                "gold sample not found for this task")));
      }
    }
    if (samples.stream().anyMatch(sample -> optimizationItemIds.contains(sample.itemId()))) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_OPTIMIZATION_HOLDOUT_OVERLAP",
          "验证集包含已用于规则优化的原题，请更换金标样本");
    }
    return dedupeByItem(samples);
  }

  private List<AiReviewEvalRepository.GoldSampleRecord> dedupeByItem(
      List<AiReviewEvalRepository.GoldSampleRecord> samples) {
    LinkedHashMap<Long, AiReviewEvalRepository.GoldSampleRecord> byItem = new LinkedHashMap<>();
    for (AiReviewEvalRepository.GoldSampleRecord sample : samples) {
      AiReviewEvalRepository.GoldSampleRecord existing = byItem.get(sample.itemId());
      if (existing == null || sample.sampleId() > existing.sampleId()) {
        byItem.put(sample.itemId(), sample);
      }
    }
    return new ArrayList<>(byItem.values());
  }

  private JsonNode frozenInput(AiReviewEvalRepository.GoldSampleRecord sample) {
    JsonNode snapshot = readJsonNode(sample.inputSnapshotJson());
    JsonNode input = snapshot == null ? null
        : (snapshot.has("input") ? snapshot.get("input") : snapshot);
    if (input == null || !input.isObject()) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_GOLD_INPUT_MISSING",
          "gold sample input snapshot is missing");
    }
    return input.deepCopy();
  }

  private JsonNode expectedScores(AiReviewEvalRepository.GoldSampleRecord sample) {
    JsonNode goldLabels = readJsonNode(sample.goldLabelsJson());
    if (goldLabels == null || !goldLabels.isObject()) {
      return null;
    }
    JsonNode scores = goldLabels.get("expectedScores");
    if (scores == null || scores.isNull() || !scores.isObject() || scores.isEmpty()) {
      return null;
    }
    return scores.deepCopy();
  }

  private JsonNode expectedFieldPaths(
      AiReviewEvalRepository.GoldSampleRecord sample, JsonNode frozenInput) {
    JsonNode goldLabels = readJsonNode(sample.goldLabelsJson());
    if (goldLabels != null && goldLabels.isObject() && goldLabels.has("expectedFieldPaths")) {
      JsonNode paths = goldLabels.get("expectedFieldPaths");
      // 显式保存的数组（含 []）原样冻结；显式 null 不回落 changedFields。
      if (paths != null && paths.isArray()) {
        return paths.deepCopy();
      }
      return null;
    }
    return deriveFieldPaths(frozenInput, sample.fieldChangesJson());
  }

  /** changedFields 默认派生：先按冻结 Schema 校验，再做 RFC 6901 转义；未知/缺失返回 null。 */
  private JsonNode deriveFieldPaths(JsonNode frozenInput, String fieldChangesJson) {
    JsonNode changed = readJsonNode(fieldChangesJson);
    if (changed == null || !changed.isArray()) {
      return null;
    }
    if (changed.isEmpty()) {
      return objectMapper.createArrayNode();
    }
    Set<String> schemaFields = schemaFieldNames(frozenInput);
    TreeSet<String> canonical = new TreeSet<>();
    for (JsonNode field : changed) {
      if (field == null || !field.isTextual()) {
        continue;
      }
      String fieldName = field.asText();
      if (fieldName.isBlank() || !schemaFields.contains(fieldName)) {
        continue;
      }
      canonical.add("/" + escapeFieldName(fieldName));
    }
    if (canonical.isEmpty()) {
      return null;
    }
    ArrayNode paths = objectMapper.createArrayNode();
    canonical.forEach(paths::add);
    return paths;
  }

  private Set<String> schemaFieldNames(JsonNode frozenInput) {
    Set<String> fieldNames = new LinkedHashSet<>();
    JsonNode fields = frozenInput.path("schemaSnapshot").path("fields");
    if (fields.isArray()) {
      for (JsonNode field : fields) {
        String fieldName = field.path("fieldName").asText("");
        if (!fieldName.isBlank()) {
          fieldNames.add(fieldName);
        }
      }
    }
    return fieldNames;
  }

  private String escapeFieldName(String fieldName) {
    return fieldName.replace("~", "~0").replace("/", "~1");
  }

  private JsonNode nullableChild(JsonNode node, String field) {
    JsonNode value = node == null ? null : node.get(field);
    return value == null || value.isNull() || value.isMissingNode() ? null : value;
  }

  private String normalizeExpectedDecision(String humanDecision) {
    if ("approve".equals(humanDecision)) {
      return "PASS";
    }
    if ("return".equals(humanDecision) || "revise".equals(humanDecision)) {
      return "REJECT";
    }
    throw new ApiException(
        HttpStatus.BAD_REQUEST,
        "INVALID_AI_REVIEW_GOLD_DECISION",
        "gold sample human decision must be approve, return or revise");
  }

  private String ruleHash(
      AiReviewRepository.AiReviewRuleVersionRecord version,
      String taskTitle) {
    String ruleSnapshot = AiReviewRuleSnapshots.write(
        objectMapper,
        AiReviewRuleSnapshots.toRuleRecord(version, taskTitle));
    JsonNode snapshot = readJsonNode(ruleSnapshot);
    // 规则哈希两端发布口径一致：忽略 scopeTaskTitle 显示名，否则专用规则永远无法发布。
    if (snapshot != null && snapshot.isObject()) {
      ((ObjectNode) snapshot).remove("scopeTaskTitle");
    }
    return new AiReviewExecutionSnapshots(objectMapper).hash(snapshot);
  }

  private JsonNode readContext(long runId) {
    String json = evalRepository.findEvaluationContext(runId).orElse(null);
    if (json == null || json.isBlank()) {
      // 旧 live run 没有冻结 manifest，继续走 live 口径。
      return null;
    }
    JsonNode context;
    try {
      context = objectMapper.readTree(json);
    } catch (Exception exception) {
      throw contextInvalid();
    }
    if (context == null || !context.isObject()
        || !GOLD_DATASET_VERSION.equals(context.path("datasetVersion").asText())) {
      throw contextInvalid();
    }
    return context;
  }

  private ApiException contextInvalid() {
    return new ApiException(
        HttpStatus.INTERNAL_SERVER_ERROR,
        "AI_REVIEW_EVAL_CONTEXT_INVALID",
        "evaluation context is invalid or uses an unknown dataset version");
  }

  private boolean isGoldContext(JsonNode context) {
    return context != null
        && context.isObject()
        && GOLD_DATASET_VERSION.equals(context.path("datasetVersion").asText());
  }

  private Map<Long, String> frozenHumanDecisions(JsonNode context) {
    Map<Long, String> decisions = new HashMap<>();
    JsonNode samples = context.path("samples");
    if (samples.isArray()) {
      for (JsonNode sample : samples) {
        String human = sample.path("humanDecision").asText(null);
        if (human != null && !human.isBlank()) {
          decisions.put(sample.path("annotationId").asLong(), human);
        }
      }
    }
    return decisions;
  }

  private long parsePositiveLong(String value, String code) {
    if (value == null || value.isBlank()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, code, "id is required");
    }
    try {
      long parsed = Long.parseLong(value.trim());
      if (parsed <= 0) {
        throw new NumberFormatException("non-positive");
      }
      return parsed;
    } catch (NumberFormatException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, code, "id format is invalid");
    }
  }

  private JsonNode readJsonNode(String json) {
    if (json == null || json.isBlank()) {
      return null;
    }
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      return null;
    }
  }

  private AiReviewEvalRunResponse toRunResponse(
      AiReviewEvalRepository.EvalRunRecord run,
      JsonNode context) {
    return new AiReviewEvalRunResponse(
        Long.toString(run.id()),
        Long.toString(run.ruleId()),
        run.baselineVersion(),
        run.candidateVersion(),
        Long.toString(run.taskId()),
        AiReviewTextNormalizer.repairUtf8Mojibake(run.taskTitle()),
        run.sampleLimit(),
        run.status(),
        run.totalItems(),
        run.completedItems(),
        run.failedItems(),
        readJsonOrNull(run.summaryJson()),
        run.errorSummary(),
        run.createdByName(),
        formatDateTime(run.createdAt()),
        formatDateTime(run.startedAt()),
        formatDateTime(run.finishedAt()),
        evaluationContextSummary(context));
  }

  private JsonNode evaluationContextSummary(JsonNode context) {
    if (context == null || !context.isObject()) {
      return null;
    }
    ObjectNode summary = objectMapper.createObjectNode();
    summary.put("datasetVersion", context.path("datasetVersion").asText(""));
    summary.put("bootstrap", context.path("bootstrap").asBoolean(false));
    summary.put("baselineVersion", context.path("baselineVersion").asInt(0));
    summary.put("candidateVersion", context.path("candidateVersion").asInt(0));
    summary.put("sampleCount", context.path("samples").size());
    summary.put("baselineRuleHash", context.path("baselineRuleHash").asText(""));
    summary.put("candidateRuleHash", context.path("candidateRuleHash").asText(""));
    summary.put("environmentHash", context.path("environmentHash").asText(""));
    summary.put("manifestHash", context.path("manifestHash").asText(""));
    summary.put("capturedAt", context.path("capturedAt").asText(""));
    return summary;
  }

  private AiReviewEvalItemResponse toItemResponse(
      AiReviewEvalRepository.EvalItemRecord item,
      String humanDecision) {
    return new AiReviewEvalItemResponse(
        Long.toString(item.id()),
        Long.toString(item.annotationId()),
        item.ruleVersion(),
        item.status(),
        item.decision(),
        item.totalScore(),
        readJsonOrNull(item.scoresJson()),
        AiReviewTextNormalizer.repairUtf8Mojibake(item.comment()),
        readStringList(item.riskFlagsJson()),
        readStringList(item.evidenceJson()),
        AiReviewFieldIssueResponse.fromJson(readJsonOrNull(item.fieldIssuesJson())),
        item.inputTokens(),
        item.outputTokens(),
        item.totalTokens(),
        item.latencyMs(),
        item.errorSummary(),
        humanDecision,
        item.executionSnapshotJson() == null ? null : readJsonOrNull(item.executionSnapshotJson()));
  }

  private JsonNode readJsonOrNull(String json) {
    if (json == null || json.isBlank()) {
      return objectMapper.nullNode();
    }
    try {
      return objectMapper.readTree(json);
    } catch (Exception exception) {
      return objectMapper.nullNode();
    }
  }

  private String writeJson(JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException exception) {
      throw new ApiException(
          HttpStatus.INTERNAL_SERVER_ERROR,
          "AI_REVIEW_EVAL_CONTEXT_INVALID",
          "evaluation context cannot be serialized");
    }
  }

  private List<String> readStringList(String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    try {
      return objectMapper.readValue(json, STRING_LIST).stream()
          .map(AiReviewTextNormalizer::repairUtf8Mojibake)
          .toList();
    } catch (Exception exception) {
      return List.of();
    }
  }

  private String formatDateTime(LocalDateTime dateTime) {
    return dateTime == null ? "" : DATE_TIME.format(dateTime);
  }

  private AuthenticatedUser requireOwner(Authentication authentication) {
    if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    if (!principal.roles().contains("owner")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "owner role is required");
    }
    return principal;
  }
}
