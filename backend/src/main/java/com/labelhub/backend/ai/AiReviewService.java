package com.labelhub.backend.ai;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.annotation.AnnotationRepository;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.task.PageResponse;
import com.labelhub.backend.workflow.StateMachineService;
import com.labelhub.backend.workflow.WorkflowEntityType;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AiReviewService {

  private static final Logger log = LoggerFactory.getLogger(AiReviewService.class);
  private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final TypeReference<List<AiReviewDimension>> DIMENSION_LIST =
      new TypeReference<>() {};
  private static final TypeReference<Map<String, Double>> SCORE_MAP =
      new TypeReference<>() {};
  private static final TypeReference<List<String>> STRING_LIST =
      new TypeReference<>() {};
  private static final double DEFAULT_DIMENSION_MAX_SCORE = 100.0;
  private static final double DEFAULT_PASS_THRESHOLD = 80.0;
  private static final double DEFAULT_NEED_HUMAN_THRESHOLD = 70.0;
  private static final List<String> DASHBOARD_DECISIONS =
      List.of("PASS", "NEED_HUMAN_REVIEW", "REJECT");
  /** 质量指标默认 30 天：7 天窗口内人工复核样本通常不足，比率噪声过大。 */
  private static final int DEFAULT_QUALITY_DAYS = 30;
  private static final int QUALITY_RULE_GROUP_LIMIT = 20;
  private static final int QUALITY_TASK_GROUP_LIMIT = 10;
  private static final int BATCH_ENQUEUE_LIMIT = 100;
  /** 重试也不可能成功的错误码，用于老 agent 未上报 retryable 时的兜底判定。 */
  private static final List<String> NON_RETRYABLE_ERROR_CODES =
      List.of("AGENT_CONFIG_INVALID", "AGENT_AUTH_FAILED", "AGENT_INPUT_TOO_LARGE");

  private final AiReviewRepository aiReviewRepository;
  private final AiReviewQualityRepository aiReviewQualityRepository;
  private final AnnotationRepository annotationRepository;
  private final AiReviewPreviewClient previewClient;
  private final StateMachineService stateMachineService;
  private final ObjectMapper objectMapper;
  private final AiReviewProperties aiReviewProperties;
  private final AiReviewFewShotRetriever fewShotRetriever;
  private final AiReviewScoringPolicy scoringPolicy = new AiReviewScoringPolicy();
  private final AiReviewVerificationPolicy verificationPolicy = new AiReviewVerificationPolicy();

  public AiReviewService(
      AiReviewRepository aiReviewRepository,
      AiReviewQualityRepository aiReviewQualityRepository,
      AnnotationRepository annotationRepository,
      AiReviewPreviewClient previewClient,
      StateMachineService stateMachineService,
      ObjectMapper objectMapper,
      AiReviewProperties aiReviewProperties,
      AiReviewFewShotRetriever fewShotRetriever) {
    this.aiReviewRepository = aiReviewRepository;
    this.aiReviewQualityRepository = aiReviewQualityRepository;
    this.annotationRepository = annotationRepository;
    this.previewClient = previewClient;
    this.stateMachineService = stateMachineService;
    this.objectMapper = objectMapper;
    this.aiReviewProperties = aiReviewProperties;
    this.fewShotRetriever = fewShotRetriever;
  }

  public PageResponse<AiReviewRuleResponse> listRules(
      Authentication authentication,
      String status,
    String taskId,
    Integer page,
    Integer pageSize) {
    requireRuleManager(authentication);
    String normalizedStatus = normalizeRuleStatusFilter(status);
    Long parsedTaskId = parseOptionalLong(taskId, "INVALID_TASK_ID");
    int safePage = page == null || page < 1 ? 1 : page;
    int safePageSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
    long total = aiReviewRepository.countRules(normalizedStatus, parsedTaskId);
    List<AiReviewRuleResponse> items = aiReviewRepository
        .listRules(normalizedStatus, parsedTaskId, safePageSize, (safePage - 1) * safePageSize)
        .stream()
        .map(this::toRuleResponse)
        .toList();
    return new PageResponse<>(items, safePage, safePageSize, total);
  }

  public AiReviewRuleResponse getRule(Authentication authentication, long ruleId) {
    requireRuleManager(authentication);
    return aiReviewRepository.findRule(ruleId)
        .map(this::toRuleResponse)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_RULE_NOT_FOUND", "ai review rule not found"));
  }

  @Transactional
  public AiReviewRuleResponse createRule(Authentication authentication, AiReviewRuleRequest request) {
    AuthenticatedUser operator = requireRuleManager(authentication);
    ValidRuleInput input = validateRuleInput(request);
    String status = resolveCreateStatus(request == null ? null : request.status());
    long ruleId = aiReviewRepository.createRule(
        input.name(),
        input.scopeTaskId(),
        input.promptTemplate(),
        input.dimensionsJson(),
        input.passThreshold(),
        input.needHumanThreshold(),
        input.maxRetry(),
        input.retryBackoffSec(),
        status,
        operator.id());
    AiReviewRepository.AiReviewRuleRecord created = aiReviewRepository.findRule(ruleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_NOT_FOUND",
            "ai review rule not found"));
    recordRuleVersion(operator, created, "created");
    return getRule(authentication, ruleId);
  }

  @Transactional
  public AiReviewRuleResponse updateRule(
      Authentication authentication,
      long ruleId,
      AiReviewRuleRequest request) {
    AuthenticatedUser operator = requireRuleManager(authentication);
    AiReviewRepository.AiReviewRuleRecord locked = lockRule(ruleId);
    ValidRuleInput input = validateRuleInput(request);
    String status = resolveUpdateStatus(request == null ? null : request.status(), locked);
    int updated = aiReviewRepository.updateRule(
        ruleId,
        input.name(),
        input.scopeTaskId(),
        input.promptTemplate(),
        input.dimensionsJson(),
        input.passThreshold(),
        input.needHumanThreshold(),
        input.maxRetry(),
        input.retryBackoffSec(),
        status);
    if (updated == 0) {
      throw new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_RULE_NOT_FOUND", "ai review rule not found");
    }
    AiReviewRepository.AiReviewRuleRecord current = aiReviewRepository.findRule(ruleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_NOT_FOUND",
            "ai review rule not found"));
    recordRuleVersion(operator, current, "updated");
    return getRule(authentication, ruleId);
  }

  /** 只提交 Agent 生成的 Prompt；模型调用在事务之外，版本锁只覆盖草稿和来源写入。 */
  @Transactional
  public AiReviewRuleResponse saveOptimizedPrompt(
      Authentication authentication, long ruleId, int expectedVersion,
      AiReviewRepository.AiReviewRuleRecord baseline, String prompt, long taskId,
      String explanation, String screeningJson, Map<Long, Long> sampleIdsByItem) {
    AuthenticatedUser operator = requireRuleManager(authentication);
    AiReviewRepository.AiReviewRuleRecord locked = lockRule(ruleId);
    if (locked.version() != expectedVersion
        || (locked.publishedVersion() == null ? locked.version() : locked.publishedVersion()) != baseline.version()) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_OPTIMIZATION_VERSION_CONFLICT",
          "规则版本已变化，请刷新后重新优化");
    }
    if (sampleIdsByItem.keySet().stream().anyMatch(aiReviewRepository::hasGoldForItem)) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_OPTIMIZATION_HOLDOUT_OVERLAP",
          "所选训练样本原题已有金标，请更换错例");
    }
    if (aiReviewRepository.updateRule(ruleId, baseline.name(), baseline.scopeTaskId(), prompt,
        baseline.dimensionsJson(), baseline.passThreshold(), baseline.needHumanThreshold(),
        baseline.maxRetry(), baseline.retryBackoffSec(), locked.status()) == 0) {
      throw new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_RULE_NOT_FOUND", "ai review rule not found");
    }
    AiReviewRepository.AiReviewRuleRecord current = aiReviewRepository.findRule(ruleId)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_RULE_NOT_FOUND",
            "ai review rule not found"));
    recordRuleVersion(operator, current, "从人工反馈优化 Prompt");
    aiReviewRepository.recordOptimization(ruleId, current.version(), taskId, baseline.version(),
        explanation, screeningJson);
    sampleIdsByItem.forEach((itemId, sampleId) ->
        aiReviewRepository.recordOptimizationSource(ruleId, current.version(), itemId, sampleId));
    return toRuleResponse(current);
  }

  @Transactional
  public void deleteRule(Authentication authentication, long ruleId) {
    requireRuleManager(authentication);
    aiReviewRepository.deleteRule(ruleId);
  }

  @Transactional
  public AiReviewRuleResponse toggleRule(
      Authentication authentication,
      long ruleId,
      ToggleAiReviewRuleRequest request) {
    AuthenticatedUser operator = requireRuleManager(authentication);
    AiReviewRepository.AiReviewRuleRecord locked = lockRule(ruleId);
    String status = normalizeRuleStatus(request == null ? null : request.status());
    if ("enabled".equals(status) && locked.publishedVersion() == null) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_RULE_NOT_PUBLISHED",
          "an unpublished rule cannot be enabled; publish after evaluation");
    }
    int updated = aiReviewRepository.toggleRule(ruleId, status);
    if (updated == 0) {
      throw new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_RULE_NOT_FOUND", "ai review rule not found");
    }
    AiReviewRepository.AiReviewRuleRecord current = aiReviewRepository.findRule(ruleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_NOT_FOUND",
            "ai review rule not found"));
    recordRuleVersion(operator, current, "status changed to " + status);
    return getRule(authentication, ruleId);
  }

  public List<AiReviewRuleVersionSummaryResponse> listRuleVersions(
      Authentication authentication,
      long ruleId) {
    requireRuleManager(authentication);
    return aiReviewRepository.listRuleVersions(ruleId).stream()
        .map(record -> new AiReviewRuleVersionSummaryResponse(
            record.version(),
            record.name(),
            record.status(),
            record.changedByName(),
            record.changeReason(),
            formatDateTime(record.createdAt())))
        .toList();
  }

  public AiReviewRuleVersionDetailResponse getRuleVersion(
      Authentication authentication,
      long ruleId,
      int version) {
    requireRuleManager(authentication);
    AiReviewRepository.AiReviewRuleVersionRecord record = aiReviewRepository
        .findRuleVersion(ruleId, version)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_VERSION_NOT_FOUND",
            "ai review rule version not found"));
    return new AiReviewRuleVersionDetailResponse(
        record.version(),
        record.name(),
        record.scopeTaskId() == null ? null : Long.toString(record.scopeTaskId()),
        record.promptTemplate(),
        readDimensions(record.dimensionsJson()),
        record.passThreshold() == null ? 0D : record.passThreshold(),
        record.needHumanThreshold() == null ? 0D : record.needHumanThreshold(),
        record.maxRetry(),
        record.retryBackoffSec(),
        record.status(),
        record.changedByName(),
        record.changeReason(),
        formatDateTime(record.createdAt()));
  }

  @Transactional
  public AiReviewRuleResponse rollbackRule(
      Authentication authentication,
      long ruleId,
      AiReviewRuleRollbackRequest request) {
    AuthenticatedUser operator = requireRuleManager(authentication);
    AiReviewRepository.AiReviewRuleRecord locked = lockRule(ruleId);
    int targetVersion = request == null || request.version() == null ? 0 : request.version();
    if (targetVersion <= 0) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_RULE_VERSION",
          "rule version is required");
    }
    AiReviewRepository.AiReviewRuleVersionRecord target = aiReviewRepository
        .findRuleVersion(ruleId, targetVersion)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_VERSION_NOT_FOUND",
            "ai review rule version not found"));
    // 只把目标版本复制为新草稿，保留当前启用状态与已发布指针，不自动切回。
    int updated = aiReviewRepository.updateRule(
        ruleId,
        target.name(),
        target.scopeTaskId(),
        target.promptTemplate(),
        target.dimensionsJson(),
        target.passThreshold() == null ? 0D : target.passThreshold(),
        target.needHumanThreshold() == null ? 0D : target.needHumanThreshold(),
        target.maxRetry(),
        target.retryBackoffSec(),
        locked.status());
    if (updated == 0) {
      throw new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_RULE_NOT_FOUND", "ai review rule not found");
    }
    AiReviewRepository.AiReviewRuleRecord current = aiReviewRepository.findRule(ruleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_NOT_FOUND",
            "ai review rule not found"));
    String reason = request == null || request.reason() == null || request.reason().isBlank()
        ? "copy v" + targetVersion + " as candidate"
        : "copy v" + targetVersion + " as candidate: " + request.reason().trim();
    recordRuleVersion(operator, current, reason);
    return getRule(authentication, ruleId);
  }

  private void recordRuleVersion(
      AuthenticatedUser operator,
      AiReviewRepository.AiReviewRuleRecord rule,
      String changeReason) {
    aiReviewRepository.insertRuleVersion(
        rule.id(),
        rule.version(),
        rule.name(),
        rule.scopeTaskId(),
        rule.promptTemplate(),
        rule.dimensionsJson(),
        rule.passThreshold(),
        rule.needHumanThreshold(),
        rule.maxRetry(),
        rule.retryBackoffSec(),
        rule.status(),
        operator.id(),
        changeReason);
  }

  public AiReviewRulePreviewResponse previewRule(
      Authentication authentication,
      AiReviewRulePreviewRequest request) {
    AuthenticatedUser operator = requireRuleManager(authentication);
    if (request == null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_RULE",
          "ai review rule request is required");
    }
    ValidRuleInput valid = validateRuleInput(new AiReviewRuleRequest(
        request.name(),
        request.scopeTaskId(),
        request.promptTemplate(),
        request.dimensions(),
        request.passThreshold(),
        request.needHumanThreshold(),
        request.maxRetry(),
        request.retryBackoffSec(),
        request.status()));
    String mode = normalizePreviewMode(request.mode());
    Long annotationId = parseOptionalLong(request.annotationId(), "INVALID_ANNOTATION_ID");
    if (annotationId == null) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_ANNOTATION_ID",
          "annotationId is required");
    }
    AiReviewRepository.PreviewSampleRecord sample = aiReviewRepository
        .findPreviewSample(annotationId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_PREVIEW_SAMPLE_NOT_FOUND",
            "preview sample not found"));
    AiReviewRepository.AiReviewRuleRecord draft = new AiReviewRepository.AiReviewRuleRecord(
        0L,
        valid.name(),
        valid.scopeTaskId(),
        sample.taskTitle(),
        valid.promptTemplate(),
        valid.dimensionsJson(),
        valid.passThreshold(),
        valid.needHumanThreshold(),
        valid.maxRetry(),
        valid.retryBackoffSec(),
        valid.status(),
        0,
        null,
        LocalDateTime.now(),
        LocalDateTime.now());
    String ruleSnapshot = writeRuleSnapshot(draft);
    JsonNode rawPayload = readJson(sample.rawPayloadJson());
    JsonNode answerJson = readJson(sample.answerJson());
    JsonNode schemaSnapshot = readJson(sample.schemaSnapshotJson());
    // 预览用当前 sample 的 task/item 检索一次；检索器返回完整对象（含空 examples）。
    JsonNode contextSnapshot = fewShotRetriever.retrieve(
        sample.taskId(), Set.of(sample.itemId()), rawPayload, answerJson, schemaSnapshot);
    ObjectNode payload = objectMapper.createObjectNode();
    payload.put("mode", mode);
    payload.put("taskTitle", sample.taskTitle());
    payload.set("rawPayload", rawPayload);
    payload.set("answerJson", answerJson);
    payload.set("schemaSnapshot", schemaSnapshot);
    payload.set("ruleSnapshot", readJson(ruleSnapshot));
    payload.set("contextSnapshot", contextSnapshot);
    JsonNode response = previewClient.preview(payload);
    // mode=run 且 Agent 返回含 context 的 v2 快照时，按 payload 核验内容与哈希；
    // 无 context 的快照保持旧预览读取路径，绝不把上下文注入老快照。
    if ("run".equals(mode)) {
      validateRunContextSnapshot(response, payload);
    }
    log.info(
        "ai review preview requested, ruleName={}, annotationId={}, mode={}, operatorId={}",
        valid.name(),
        annotationId,
        mode,
        operator.id());
    return new AiReviewRulePreviewResponse(
        response.path("systemPrompt").asText(""),
        response.path("userPrompt").asText(""),
        response.path("promptChars").asInt(0),
        response.path("estimatedTokens").asInt(0),
        response.hasNonNull("modelName") ? response.get("modelName").asText() : null,
        response.get("rawResponse"),
        response.get("parsed"),
        response.path("latencyMs").asLong(0),
        response.get("usage"));
  }

  public PageResponse<AiReviewJobResponse> listJobs(
      Authentication authentication,
      String status,
      String ruleId,
      String taskId,
      Integer page,
      Integer pageSize) {
    requireAiManager(authentication);
    String normalizedStatus = normalizeJobStatusFilter(status);
    Long parsedRuleId = parseOptionalLong(ruleId, "INVALID_AI_REVIEW_RULE_ID");
    Long parsedTaskId = parseOptionalLong(taskId, "INVALID_TASK_ID");
    int safePage = page == null || page < 1 ? 1 : page;
    int safePageSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
    long total = aiReviewRepository.countJobs(normalizedStatus, parsedRuleId, parsedTaskId);
    List<AiReviewJobResponse> items = aiReviewRepository
        .listJobs(normalizedStatus, parsedRuleId, parsedTaskId, safePageSize, (safePage - 1) * safePageSize)
        .stream()
        .map(this::toResponse)
        .toList();
    return new PageResponse<>(items, safePage, safePageSize, total);
  }

  public AiDashboardKpiResponse getDashboardKpi(Authentication authentication) {
    requireAiManager(authentication);
    AiReviewRepository.DashboardKpiRecord record = aiReviewRepository.getDashboardKpi();
    double passRate = record.succeededJobs() == 0
        ? 0D
        : (double) record.passJobs() / record.succeededJobs();
    double avgTokensPerJob = record.tokenJobCount() == 0
        ? 0D
        : (double) record.totalTokens() / record.tokenJobCount();
    return new AiDashboardKpiResponse(
        record.totalJobs(),
        record.succeededJobs(),
        record.failedJobs(),
        record.pendingJobs(),
        record.runningJobs(),
        record.needHumanJobs(),
        passRate,
        record.avgDurationSec() == null ? 0D : record.avgDurationSec(),
        record.inputTokens(),
        record.outputTokens(),
        record.totalTokens(),
        avgTokensPerJob);
  }

  public List<AiDecisionDistributionResponse> getDashboardDecisionDistribution(Authentication authentication) {
    requireAiManager(authentication);
    Map<String, Long> counts = new LinkedHashMap<>();
    DASHBOARD_DECISIONS.forEach(decision -> counts.put(decision, 0L));
    for (AiReviewRepository.DashboardDecisionCountRecord record : aiReviewRepository.listDashboardDecisionCounts()) {
      if (counts.containsKey(record.decision())) {
        counts.put(record.decision(), record.count());
      }
    }
    return counts.entrySet().stream()
        .map(entry -> new AiDecisionDistributionResponse(entry.getKey(), entry.getValue()))
        .toList();
  }

  public List<AiDailyTrendResponse> getDashboardTrend(Authentication authentication, Integer days) {
    requireAiManager(authentication);
    int normalizedDays = normalizeDashboardDays(days);
    LocalDate endDate = LocalDate.now();
    LocalDate startDate = endDate.minusDays(normalizedDays - 1L);
    Map<LocalDate, AiDailyTrendResponse> trend = new LinkedHashMap<>();
    for (int i = 0; i < normalizedDays; i++) {
      LocalDate date = startDate.plusDays(i);
      trend.put(date, new AiDailyTrendResponse(date.toString(), 0L, 0L, 0L, 0L));
    }
    for (AiReviewRepository.DashboardDailyTrendRecord record
        : aiReviewRepository.listDashboardTrend(startDate, endDate.plusDays(1))) {
      trend.put(record.date(), new AiDailyTrendResponse(
          record.date().toString(),
          record.total(),
          record.pass(),
          record.needHuman(),
          record.reject()));
    }
    return List.copyOf(trend.values());
  }

  public List<AiTaskVolumeResponse> getDashboardTaskVolumes(Authentication authentication) {
    requireAiManager(authentication);
    return aiReviewRepository.listDashboardTaskVolumes()
        .stream()
        .map(record -> new AiTaskVolumeResponse(
            Long.toString(record.taskId()),
            record.taskTitle(),
            record.total(),
            record.pass(),
            record.needHuman(),
            record.reject()))
        .toList();
  }

  public AiQualityOverviewResponse getQualityOverview(
      Authentication authentication, Integer days, String taskId, String ruleId) {
    requireAiManager(authentication);
    int windowDays = normalizeDashboardDays(days == null ? DEFAULT_QUALITY_DAYS : days);
    Long parsedTaskId = parseOptionalLong(taskId, "INVALID_TASK_ID");
    Long parsedRuleId = parseOptionalLong(ruleId, "INVALID_AI_REVIEW_RULE_ID");
    AiReviewQualityRepository.QualityFilter filter = qualityWindow(windowDays, parsedTaskId, parsedRuleId);
    List<AiReviewQualityRepository.QualityMatrixRecord> cells = aiReviewQualityRepository.getQualityMatrix(filter);
    AiQualityMetrics.Summary summary = AiQualityMetrics.summarize(cells);
    AiReviewQualityRepository.DecisionWindowCountsRecord decided =
        aiReviewQualityRepository.getDecisionWindowCounts(filter);
    return new AiQualityOverviewResponse(
        windowDays,
        summary.reviewedSamples(),
        summary.rejectSamples(),
        summary.passSamples(),
        summary.falseRejectCount(),
        summary.missCount(),
        summary.strictAgreeCount(),
        summary.falseRejectRate(),
        summary.missRate(),
        summary.agreementRate(),
        toMatrixCells(cells),
        decided.decidedTotal(),
        decided.needHumanTotal(),
        ratio(decided.needHumanTotal(), decided.decidedTotal()),
        decided.passTotal(),
        decided.passReviewed(),
        ratio(decided.passReviewed(), decided.passTotal()));
  }

  public List<AiQualityGroupResponse> getQualityGroups(
      Authentication authentication, String groupBy, Integer days, String taskId) {
    requireAiManager(authentication);
    String normalizedGroupBy = normalizeQualityGroupBy(groupBy);
    int windowDays = normalizeDashboardDays(days == null ? DEFAULT_QUALITY_DAYS : days);
    Long parsedTaskId = parseOptionalLong(taskId, "INVALID_TASK_ID");
    AiReviewQualityRepository.QualityFilter filter = qualityWindow(windowDays, parsedTaskId, null);
    List<AiQualityMetrics.GroupSummary> summaries = AiQualityMetrics.summarizeByGroup(
        aiReviewQualityRepository.getQualityGroupMatrix(normalizedGroupBy, filter));
    int limit = "rule".equals(normalizedGroupBy) ? QUALITY_RULE_GROUP_LIMIT : QUALITY_TASK_GROUP_LIMIT;
    // 立方体按「组 × 12 格」展开，SQL 里 LIMIT 会切掉某些组的格子，因此排序截断放在聚合之后。
    return summaries.stream()
        .sorted(Comparator
            .comparingLong((AiQualityMetrics.GroupSummary group) -> group.summary().reviewedSamples())
            .reversed()
            .thenComparing(group -> Long.parseLong(group.groupKey()), Comparator.reverseOrder()))
        .limit(limit)
        .map(group -> new AiQualityGroupResponse(
            group.groupKey(),
            group.groupName(),
            group.ruleVersion(),
            group.summary().reviewedSamples(),
            group.summary().rejectSamples(),
            group.summary().falseRejectCount(),
            group.summary().passSamples(),
            group.summary().missCount(),
            group.summary().needHumanCount(),
            group.summary().strictAgreeCount(),
            group.summary().falseRejectRate(),
            group.summary().missRate(),
            group.summary().agreementRate()))
        .toList();
  }

  @Transactional
  public AiReviewJobClaimResponse claimNext(
      Authentication authentication,
      AiReviewJobClaimRequest request) {
    AuthenticatedUser operator = requireAiOperator(authentication);
    boolean contextEnabled = request != null && Boolean.TRUE.equals(request.contextSnapshotEnabled());
    AiReviewRepository.AiReviewJobRecord job = (contextEnabled
        ? aiReviewRepository.findNextPendingJobWithContext()
        : aiReviewRepository.findNextPendingJob())
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_JOB_NOT_FOUND",
            "pending ai review job not found"));
    String runToken = UUID.randomUUID().toString();
    // 只有声明支持心跳的持有者才设租约；老 agent 不发 body，租约留空，回收器天然跳过。
    boolean heartbeatEnabled = request != null && Boolean.TRUE.equals(request.heartbeatEnabled());
    Integer leaseSeconds = heartbeatEnabled ? aiReviewProperties.getLeaseSeconds() : null;
    aiReviewRepository.markRunning(job.id(), runToken, leaseSeconds);
    stateMachineService.audit(
        WorkflowEntityType.AI_REVIEW_JOB,
        job.id(),
        operator,
        resolveOperatorRole(operator),
        "ai_review.start",
        job.status(),
        "running",
        "ai review job claimed",
        Map.of("jobId", job.id(), "status", job.status()),
        Map.of("jobId", job.id(), "status", "running", "heartbeatEnabled", heartbeatEnabled),
        null);
    AiReviewRepository.AiReviewJobRecord running = lockJob(job.id());
    AiReviewRepository.AiReviewJobPayloadRecord payload = aiReviewRepository.findJobPayload(job.id())
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_JOB_NOT_FOUND",
            "ai review job payload not found"));
    JsonNode contextSnapshot = null;
    if (contextEnabled) {
      String frozen = payload.contextSnapshotJson();
      if (frozen != null && !frozen.isBlank()) {
        // 重试复用已冻结的 JSON，不重新检索。
        contextSnapshot = readJson(frozen);
      } else {
        // 首次支持上下文的 claim：在现 job 锁事务内检索（排除当前 itemId）并持久化。
        contextSnapshot = fewShotRetriever.retrieve(
            payload.taskId(),
            Set.of(payload.itemId()),
            buildRawPayload(payload),
            readJson(payload.answerJson()),
            readJson(payload.schemaSnapshotJson()));
        aiReviewRepository.freezeJobContextSnapshot(job.id(), writeJson(contextSnapshot));
      }
    }
    return new AiReviewJobClaimResponse(
        toResponse(running),
        Long.toString(payload.taskId()),
        payload.taskTitle(),
        Long.toString(payload.annotationId()),
        runToken,
        buildRawPayload(payload),
        readJson(payload.answerJson()),
        readJson(payload.schemaSnapshotJson()),
        normalizeRuleSnapshot(payload.ruleSnapshotJson()),
        contextSnapshot);
  }

  /** 心跳续租。高频操作，不写审计，只延长 lease_expires_at。 */
  @Transactional
  public AiReviewJobResponse heartbeat(
      Authentication authentication,
      long jobId,
      AiReviewHeartbeatRequest request) {
    requireAiOperator(authentication);
    AiReviewRepository.AiReviewJobRecord job = lockJob(jobId);
    if (!"running".equals(job.status())) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_JOB_NOT_RUNNING", "ai review job is not running");
    }
    ensureFreshRunToken(authentication, job, request == null ? null : request.runToken(), "heartbeat");
    aiReviewRepository.renewLease(job.id(), aiReviewProperties.getLeaseSeconds());
    return toResponse(lockJob(job.id()));
  }

  @Transactional
  public AiReviewJobResponse complete(
      Authentication authentication,
      long jobId,
      AiReviewCompleteRequest request) {
    AuthenticatedUser operator = requireAiOperator(authentication);
    AiReviewRepository.AiReviewJobRecord job = lockJob(jobId);
    if (!"running".equals(job.status())) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_JOB_NOT_RUNNING", "ai review job is not running");
    }
    ensureFreshRunToken(authentication, job, request == null ? null : request.runToken(), "complete");
    JsonNode scores = request == null ? null : request.scores();
    ObjectNode ruleSnapshot = normalizeRuleSnapshot(job.ruleSnapshotJson());
    double passThreshold = ruleSnapshot.path("passThreshold").asDouble(DEFAULT_PASS_THRESHOLD);
    double needHumanThreshold =
        ruleSnapshot.path("needHumanThreshold").asDouble(DEFAULT_NEED_HUMAN_THRESHOLD);
    AiReviewScoringPolicy.Result scoring = scoringPolicy.score(
        scores,
        parseDimensionsFromSnapshot(job.ruleSnapshotJson()),
        passThreshold,
        needHumanThreshold);
    logModelScoringOverride(job, request, scoring);

    JsonNode executionSnapshot = request == null ? null : request.executionSnapshot();
    String modelName = request == null ? null : request.modelName();
    JsonNode responseJson = request == null ? null : request.responseJson();
    String frozenContextJson = job.contextSnapshotJson();
    boolean contextFrozen = frozenContextJson != null && !frozenContextJson.isBlank();
    // 已冻结上下文的任务必须收到带匹配 context/hash 的快照；旧 Agent 无 DB 上下文时维持现状。
    if ((executionSnapshot != null && !executionSnapshot.isNull()) || contextFrozen) {
      AiReviewRepository.AiReviewJobPayloadRecord payload = aiReviewRepository.findJobPayload(job.id())
          .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND,
              "AI_REVIEW_JOB_NOT_FOUND", "ai review job payload not found"));
      JsonNode expectedContext = contextFrozen ? readJson(frozenContextJson) : null;
      AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
      executionSnapshot = snapshots.validate(executionSnapshot,
          snapshots.input(payload.taskTitle(), buildRawPayload(payload), readJson(payload.answerJson()),
              readJson(payload.schemaSnapshotJson())),
          ruleSnapshot, expectedContext, modelName, "job");
      if (executionSnapshot != null && !executionSnapshot.isNull()) {
        snapshots.validateIdentity(executionSnapshot, payload.taskId(), payload.annotationId(), job.id());
        snapshots.validateResponse(executionSnapshot, responseJson);
      }
    }

    // 独立判定是否必须核验，并应用核验守卫：不信任 Agent 上报的 required 与 decision。
    String finalDecision = verificationPolicy.apply(
        executionSnapshot, scoring.decision(), request == null ? null : request.riskFlags(),
        request == null ? null : request.fieldIssues());

    aiReviewRepository.createResult(
        job.id(),
        writeNullableJson(scores),
        scoring.totalScore(),
        finalDecision,
        request == null ? null : request.comment(),
        writeNullableJson(request == null ? null : request.riskFlags()),
        writeNullableJson(request == null ? null : request.evidence()),
        writeNullableJson(request == null ? null : request.fieldIssues()),
        request == null ? null : request.promptSnapshot(),
        writeNullableJson(request == null ? null : request.responseJson()),
        request == null ? null : request.modelName(),
        request == null ? null : request.latencyMs(),
        request == null ? null : request.inputTokens(),
        request == null ? null : request.outputTokens(),
        request == null ? null : request.totalTokens(),
        writeNullableJson(executionSnapshot));
    aiReviewRepository.markSucceeded(job.id());
    int annotationUpdated = aiReviewRepository.updateAnnotationStatusIfCurrent(
        job.annotationId(), "ai_reviewing", "reviewing");
    stateMachineService.audit(
        WorkflowEntityType.AI_REVIEW_JOB,
        job.id(),
        operator,
        resolveOperatorRole(operator),
        "ai_review.complete",
        job.status(),
        "succeeded",
        "ai review completed",
        Map.of("jobId", job.id(), "status", job.status()),
        Map.of(
            "jobId", job.id(),
            "status", "succeeded",
            "decision", finalDecision,
            "totalScore", scoring.totalScore()),
        null);
    if (annotationUpdated > 0) {
      stateMachineService.audit(
          WorkflowEntityType.ANNOTATION,
          job.annotationId(),
          operator,
          resolveOperatorRole(operator),
          "ai_review.complete",
          "ai_reviewing",
          "reviewing",
          "ai review completed",
          Map.of("annotationId", job.annotationId(), "status", "ai_reviewing"),
          Map.of(
              "annotationId", job.annotationId(),
              "status", "reviewing",
              "decision", finalDecision),
          null);
    }
    return toResponse(lockJob(job.id()));
  }

  @Transactional
  public AiReviewJobResponse fail(
      Authentication authentication,
      long jobId,
      AiReviewFailRequest request) {
    AuthenticatedUser operator = requireAiOperator(authentication);
    AiReviewRepository.AiReviewJobRecord job = lockJob(jobId);
    if (!List.of("pending", "running").contains(job.status())) {
      throw new ApiException(HttpStatus.CONFLICT, "AI_REVIEW_JOB_NOT_FAILABLE", "ai review job cannot fail from current state");
    }
    if ("running".equals(job.status())) {
      ensureFreshRunToken(authentication, job, request == null ? null : request.runToken(), "fail");
    }
    String errorSummary = request == null ? null : request.errorSummary();
    boolean retryable = request != null && request.retryable() != null
        ? request.retryable()
        : inferRetryableFromSummary(errorSummary);
    aiReviewRepository.markFailed(job.id(), errorSummary);
    stateMachineService.audit(
        WorkflowEntityType.AI_REVIEW_JOB,
        job.id(),
        operator,
        resolveOperatorRole(operator),
        "ai_review.fail",
        job.status(),
        "failed",
        errorSummary,
        Map.of("jobId", job.id(), "status", job.status()),
        Map.of("jobId", job.id(), "status", "failed", "retryable", retryable),
        null);

    RetryPolicy policy = parseRetryPolicy(job.ruleSnapshotJson());
    // 不可重试的失败（配置错误、鉴权失败、输入超限）直接走耗尽路径落人工，重试只会重复失败。
    if (retryable && job.retryCount() < policy.maxRetry()) {
      AiReviewRepository.AiReviewJobRecord failed = lockJob(job.id());
      aiReviewRepository.retry(job.id(), policy.retryBackoffSec());
      stateMachineService.audit(
          WorkflowEntityType.AI_REVIEW_JOB,
          job.id(),
          operator,
          resolveOperatorRole(operator),
          "ai_review.retry",
          failed.status(),
          "pending",
          "ai review retry scheduled",
          Map.of("jobId", job.id(), "status", failed.status(), "retryCount", failed.retryCount()),
          Map.of("jobId", job.id(), "status", "pending", "retryCount", failed.retryCount() + 1),
          null);
      return toResponse(lockJob(job.id()));
    }

    int annotationUpdated = aiReviewRepository.updateAnnotationStatusIfCurrent(
        job.annotationId(), "ai_reviewing", "reviewing");
    if (annotationUpdated > 0) {
      stateMachineService.audit(
          WorkflowEntityType.ANNOTATION,
          job.annotationId(),
          operator,
          resolveOperatorRole(operator),
          "ai_review.fallback_to_human",
          "ai_reviewing",
          "reviewing",
          "ai review failed, fallback to human review",
          Map.of("annotationId", job.annotationId(), "status", "ai_reviewing"),
          Map.of("annotationId", job.annotationId(), "status", "reviewing", "aiFailed", true),
          null);
    }
    return toResponse(lockJob(job.id()));
  }

  @Transactional
  public AiReviewJobResponse retry(Authentication authentication, long jobId) {
    AuthenticatedUser operator = requireAiManager(authentication);
    AiReviewRepository.AiReviewJobRecord job = lockJob(jobId);
    if (!"failed".equals(job.status())) {
      throw new ApiException(HttpStatus.CONFLICT, "JOB_NOT_RETRYABLE", "only failed ai review job can retry");
    }
    aiReviewRepository.retry(job.id(), 0);
    stateMachineService.audit(
        WorkflowEntityType.AI_REVIEW_JOB,
        job.id(),
        operator,
        resolveOperatorRole(operator),
        "ai_review.retry",
        job.status(),
        "pending",
        "ai review retry requested",
        Map.of("jobId", job.id(), "status", job.status()),
        Map.of("jobId", job.id(), "status", "pending"),
        null);
    return toResponse(lockJob(job.id()));
  }

  public AiReviewBatchEnqueueResponse batchEnqueueForTask(
      Authentication authentication,
      AiReviewBatchEnqueueRequest request) {
    AuthenticatedUser operator = requireAiManager(authentication);
    Long parsedTaskId = parseOptionalLong(
        request == null ? null : request.taskId(), "INVALID_TASK_ID");
    if (parsedTaskId == null) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_TASK_ID", "taskId is required");
    }
    long taskId = parsedTaskId;
    AiReviewRepository.BatchTaskContextRecord context = aiReviewRepository
        .findBatchTaskContext(taskId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "TASK_NOT_FOUND",
            "task not found"));
    List<AiReviewRepository.BatchCandidateRecord> candidates =
        aiReviewRepository.listBatchCandidates(taskId, BATCH_ENQUEUE_LIMIT);
    if (candidates.isEmpty()) {
      return new AiReviewBatchEnqueueResponse(
          Long.toString(taskId), 0, 0, 0, 0, 0, 0);
    }

    AiReviewRepository.AiReviewRuleRecord rule =
        resolveEnabledRule(context.aiReviewRuleId(), taskId);
    String ruleSnapshot = writeRuleSnapshot(rule);
    int created = 0;
    int retried = 0;
    int skipped = 0;
    int failed = 0;
    for (AiReviewRepository.BatchCandidateRecord candidate : candidates) {
      if (candidate.jobId() == null) {
        boolean jobCreated = false;
        try {
          annotationRepository.createAiReviewJob(
              candidate.annotationId(),
              candidate.schemaVersionId(),
              rule.id(),
              ruleSnapshot);
          created++;
          jobCreated = true;
        } catch (DuplicateKeyException exception) {
          skipped++;
        } catch (DataAccessException exception) {
          failed++;
          log.warn(
              "batch ai review job creation failed, taskId={}, annotationId={}",
              taskId,
              candidate.annotationId(),
              exception);
        }
        if (jobCreated
            && "reviewing".equals(candidate.annotationStatus())
            && !candidate.hasHumanReview()) {
          try {
            aiReviewRepository.updateAnnotationStatusIfCurrent(
                candidate.annotationId(), "reviewing", "ai_reviewing");
          } catch (DataAccessException exception) {
            log.warn(
                "batch ai review status update failed, taskId={}, annotationId={}",
                taskId,
                candidate.annotationId(),
                exception);
          }
        }
      } else if ("failed".equals(candidate.jobStatus())) {
        try {
          if (aiReviewRepository.retryFailedJob(candidate.jobId()) == 1) {
            retried++;
          } else {
            skipped++;
          }
        } catch (DataAccessException exception) {
          failed++;
          log.warn(
              "batch ai review retry failed, taskId={}, jobId={}",
              taskId,
              candidate.jobId(),
              exception);
        }
      } else {
        skipped++;
      }
    }

    int eligibleTotal = (int) Math.min(Integer.MAX_VALUE, candidates.get(0).eligibleTotal());
    int remaining = Math.max(0, eligibleTotal - candidates.size());
    stateMachineService.audit(
        WorkflowEntityType.TASK,
        taskId,
        operator,
        resolveOperatorRole(operator),
        "ai_review.batch_enqueue",
        null,
        null,
        "batch ai review requested",
        Map.of("taskId", taskId, "eligibleTotal", eligibleTotal),
        Map.of(
            "taskId", taskId,
            "created", created,
            "retried", retried,
            "skipped", skipped,
            "failed", failed,
            "remaining", remaining),
        null);
    return new AiReviewBatchEnqueueResponse(
        Long.toString(taskId),
        eligibleTotal,
        created,
        retried,
        skipped,
        failed,
        remaining);
  }

  @Transactional
  public AiReviewBatchDeleteResponse batchDeleteJobs(
      Authentication authentication,
      AiReviewBatchDeleteRequest request) {
    AuthenticatedUser operator = requireAiManager(authentication);
    if (operator.roles().contains("system_agent")
        && operator.roles().stream().noneMatch(role -> List.of("owner", "reviewer", "ai_reviewer").contains(role))) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "system_agent cannot delete ai review jobs");
    }
    List<Long> jobIds = parseJobIds(request == null ? null : request.jobIds());
    List<String> deleted = new java.util.ArrayList<>();
    for (Long jobId : jobIds) {
      AiReviewRepository.AiReviewJobRecord job = lockJob(jobId);
      if (!List.of("failed", "succeeded").contains(job.status())) {
        throw new ApiException(
            HttpStatus.CONFLICT,
            "AI_REVIEW_JOB_NOT_DELETABLE",
            "only failed or succeeded ai review jobs can be deleted");
      }
      stateMachineService.audit(
          WorkflowEntityType.AI_REVIEW_JOB,
          job.id(),
          operator,
          resolveOperatorRole(operator),
          "ai_review.delete",
          job.status(),
          job.status(),
          "ai review job deleted",
          Map.of("jobId", job.id(), "status", job.status()),
          Map.of("jobId", job.id(), "deleted", true),
          null);
      aiReviewRepository.deleteJob(job.id());
      deleted.add(Long.toString(job.id()));
    }
    return new AiReviewBatchDeleteResponse(deleted.size(), deleted);
  }

  @Transactional
  public AiReviewJobResponse cancel(Authentication authentication, long jobId, AiReviewCancelRequest request) {
    AuthenticatedUser operator = requireAiManager(authentication);
    AiReviewRepository.AiReviewJobRecord job = lockJob(jobId);
    if (!"running".equals(job.status())) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_JOB_NOT_RUNNING",
          "only running ai review job can be cancelled");
    }
    String reason = request == null || request.reason() == null || request.reason().isBlank()
        ? "manual cancel and requeue"
        : request.reason().trim();
    aiReviewRepository.cancelRunning(job.id(), reason);
    stateMachineService.audit(
        WorkflowEntityType.AI_REVIEW_JOB,
        job.id(),
        operator,
        resolveOperatorRole(operator),
        "ai_review.cancel",
        job.status(),
        "pending",
        reason,
        Map.of("jobId", job.id(), "status", job.status(), "runToken", nullToEmpty(job.runToken())),
        Map.of("jobId", job.id(), "status", "pending", "runTokenInvalidated", true),
        null);
    return toResponse(lockJob(job.id()));
  }

  public AiReviewResultResponse getResult(Authentication authentication, long annotationId) {
    requireAiManager(authentication);
    return aiReviewRepository.findResultByAnnotation(annotationId)
        .map(this::toResultResponse)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_RESULT_NOT_FOUND", "ai review result not found"));
  }

  public List<AiReviewJobTimelineItem> getJobTimeline(Authentication authentication, long jobId) {
    requireAiManager(authentication);
    aiReviewRepository.findJob(jobId)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_JOB_NOT_FOUND", "ai review job not found"));
    return aiReviewRepository.listAssignmentAiJobTimeline(jobId)
        .stream()
        .flatMap(record -> buildTimelineItems(record).stream())
        .toList();
  }

  public AiReviewRepository.AiReviewRuleRecord resolveEnabledRule(Long explicitRuleId, Long taskId) {
    if (explicitRuleId != null) {
      AiReviewRepository.AiReviewRuleRecord rule = aiReviewRepository.findEnabledRule(explicitRuleId)
          .orElseThrow(() -> new ApiException(
              HttpStatus.CONFLICT,
              "AI_REVIEW_RULE_NOT_AVAILABLE",
              "selected ai review rule is not enabled"));
      if (taskId != null && rule.scopeTaskId() != null && !rule.scopeTaskId().equals(taskId)) {
        throw new ApiException(
            HttpStatus.CONFLICT,
            "AI_REVIEW_RULE_NOT_AVAILABLE",
            "selected ai review rule does not match the task scope");
      }
      return rule;
    }
    return aiReviewRepository.findDefaultEnabledRule(taskId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.CONFLICT,
            "AI_REVIEW_RULE_REQUIRED",
            "enabled ai review rule is required"));
  }

  public String writeRuleSnapshot(AiReviewRepository.AiReviewRuleRecord rule) {
    return AiReviewRuleSnapshots.write(objectMapper, rule);
  }

  private AiReviewRepository.AiReviewRuleRecord lockRule(long ruleId) {
    return aiReviewRepository.lockRule(ruleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_NOT_FOUND",
            "ai review rule not found"));
  }

  /** 新规则默认 disabled；未发布规则不能请求 enabled，必须走发布门禁。 */
  private String resolveCreateStatus(String requestedStatus) {
    if (requestedStatus == null || requestedStatus.isBlank()) {
      return "disabled";
    }
    String status = normalizeRuleStatus(requestedStatus);
    if ("enabled".equals(status)) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_RULE_NOT_PUBLISHED",
          "an unpublished rule cannot be enabled; publish after evaluation");
    }
    return status;
  }

  /** 编辑只改草稿：保留已发布指针；未发布规则不能请求 enabled；缺省沿用当前状态。 */
  private String resolveUpdateStatus(String requestedStatus, AiReviewRepository.AiReviewRuleRecord locked) {
    if (requestedStatus == null || requestedStatus.isBlank()) {
      return locked.status();
    }
    String status = normalizeRuleStatus(requestedStatus);
    if ("enabled".equals(status) && locked.publishedVersion() == null) {
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_RULE_NOT_PUBLISHED",
          "an unpublished rule cannot be enabled; publish after evaluation");
    }
    return status;
  }

  private ValidRuleInput validateRuleInput(AiReviewRuleRequest request) {
    if (request == null) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "ai review rule request is required");
    }
    String name = request.name() == null ? "" : request.name().trim();
    String promptTemplate = request.promptTemplate() == null ? "" : request.promptTemplate().trim();
    if (name.isBlank() || promptTemplate.isBlank()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "rule name and prompt are required");
    }
    List<AiReviewDimension> dimensions = request.dimensions() == null ? List.of() : request.dimensions();
    if (dimensions.isEmpty()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "at least one dimension is required");
    }
    double weightSum = 0;
    for (AiReviewDimension dimension : dimensions) {
      if (dimension.key() == null || dimension.key().isBlank()
          || dimension.label() == null || dimension.label().isBlank()) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "dimension key and label are required");
      }
      if (dimension.weight() <= 0
          || Math.abs(dimension.maxScore() - DEFAULT_DIMENSION_MAX_SCORE) > 0.0001) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "dimension maxScore must be 100 and weight must be greater than 0");
      }
      weightSum += dimension.weight();
    }
    if (Math.abs(weightSum - 1.0) > 0.001) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "dimension weights must sum to 1");
    }
    double passThreshold = request.passThreshold() <= 0
        ? DEFAULT_PASS_THRESHOLD
        : request.passThreshold();
    double needHumanThreshold = request.needHumanThreshold() <= 0
        ? DEFAULT_NEED_HUMAN_THRESHOLD
        : request.needHumanThreshold();
    if (passThreshold > DEFAULT_DIMENSION_MAX_SCORE || needHumanThreshold > DEFAULT_DIMENSION_MAX_SCORE) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "thresholds must be between 0 and 100");
    }
    if (passThreshold <= needHumanThreshold) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "passThreshold must be greater than needHumanThreshold");
    }
    int maxRetry = Math.max(0, request.maxRetry());
    int retryBackoffSec = request.retryBackoffSec() <= 0 ? 30 : request.retryBackoffSec();
    Long scopeTaskId = parseOptionalLong(request.scopeTaskId(), "INVALID_TASK_ID");
    return new ValidRuleInput(
        name,
        scopeTaskId,
        promptTemplate,
        writeDimensions(normalizeDimensionsToHundredScale(dimensions)),
        passThreshold,
        needHumanThreshold,
        maxRetry,
        retryBackoffSec,
        normalizeRuleStatus(request.status()));
  }

  /**
   * 记录模型自算值与系统重算值的差异。
   *
   * <p>请求里的 totalScore / decision 只作为诊断信息，落库一律使用确定性结果。
   */
  private void logModelScoringOverride(
      AiReviewRepository.AiReviewJobRecord job,
      AiReviewCompleteRequest request,
      AiReviewScoringPolicy.Result scoring) {
    if (request == null) {
      return;
    }

    boolean scoreDiffers = request.totalScore() == null
        || Math.abs(request.totalScore() - scoring.totalScore()) > 0.0001;
    boolean decisionDiffers = request.decision() == null
        || !request.decision().trim().equalsIgnoreCase(scoring.decision());

    if (!scoreDiffers && !decisionDiffers) {
      return;
    }

    log.info(
        "AI review scoring recomputed: jobId={}, annotationId={}, modelTotal={}, modelDecision={}, "
            + "totalScore={}, decision={}",
        job.id(),
        job.annotationId(),
        request.totalScore(),
        request.decision(),
        scoring.totalScore(),
        scoring.decision());
  }

  private List<AiReviewDimension> parseDimensionsFromSnapshot(String ruleSnapshotJson) {
    JsonNode snapshot = normalizeRuleSnapshot(ruleSnapshotJson);
    JsonNode dimensions = snapshot.path("dimensions");
    try {
      return normalizeDimensionsToHundredScale(
          objectMapper.readValue(objectMapper.treeAsTokens(dimensions), DIMENSION_LIST));
    } catch (Exception exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "rule dimensions are invalid");
    }
  }

  private RetryPolicy parseRetryPolicy(String ruleSnapshotJson) {
    JsonNode snapshot = normalizeRuleSnapshot(ruleSnapshotJson);
    return new RetryPolicy(
        snapshot.path("maxRetry").asInt(2),
        snapshot.path("retryBackoffSec").asInt(30));
  }

  /** errorSummary 形如 "错误码: 描述"，取前缀错误码判定；无法识别时保守认为可重试。 */
  private boolean inferRetryableFromSummary(String errorSummary) {
    if (errorSummary == null || errorSummary.isBlank()) {
      return true;
    }
    String code = errorSummary.trim();
    int separator = code.indexOf(':');
    if (separator > 0) {
      code = code.substring(0, separator);
    }
    return !NON_RETRYABLE_ERROR_CODES.contains(code.trim().toUpperCase(Locale.ROOT));
  }

  private AiReviewRuleResponse toRuleResponse(AiReviewRepository.AiReviewRuleRecord record) {
    return new AiReviewRuleResponse(
        Long.toString(record.id()),
        normalizeDisplayText(record.name()),
        record.scopeTaskId() == null ? null : Long.toString(record.scopeTaskId()),
        normalizeDisplayText(record.scopeTaskTitle()),
        normalizeDisplayText(record.promptTemplate()),
        normalizeDimensionsText(readDimensions(record.dimensionsJson())),
        record.passThreshold(),
        record.needHumanThreshold(),
        record.maxRetry(),
        record.retryBackoffSec(),
        record.status(),
        record.version(),
        record.publishedVersion(),
        record.publishedVersion() == null || record.publishedVersion() != record.version(),
        formatDateTime(record.updatedAt()),
        normalizeDisplayText(record.createdByName()));
  }

  private AiReviewJobResponse toResponse(AiReviewRepository.AiReviewJobRecord record) {
    return new AiReviewJobResponse(
        Long.toString(record.id()),
        Long.toString(record.annotationId()),
        Long.toString(record.taskId()),
        normalizeDisplayText(record.taskTitle()),
        record.ruleId() == null ? null : Long.toString(record.ruleId()),
        normalizeDisplayText(record.ruleName()),
        normalizeFrontendJobStatus(record.status()),
        record.decision(),
        record.totalScore(),
        record.revisionNo(),
        record.itemIndex(),
        record.itemTotal(),
        record.retryCount(),
        normalizeDisplayText(record.errorSummary()),
        formatDateTime(record.createdAt()),
        formatDateTime(record.availableAt()),
        formatDateTime(record.startedAt()),
        formatDateTime(record.finishedAt()),
        record.reclaimCount(),
        record.inputTokens(),
        record.outputTokens(),
        record.totalTokens());
  }

  private AiReviewResultResponse toResultResponse(AiReviewRepository.AiReviewResultRecord record) {
    return new AiReviewResultResponse(
        readMap(record.scoresJson()),
        record.totalScore() == null ? 0 : record.totalScore(),
        record.decision(),
        normalizeDisplayText(record.comment()),
        normalizeDisplayTexts(readStringList(record.riskFlagsJson())),
        normalizeDisplayTexts(readStringList(record.evidenceJson())),
        AiReviewFieldIssueResponse.fromJson(readJson(record.fieldIssuesJson())),
        normalizeDisplayText(record.promptSnapshot()),
        readJson(record.responseJson()),
        normalizeDisplayText(record.modelName()),
        record.latencyMs(),
        record.inputTokens(),
        record.outputTokens(),
        record.totalTokens(),
        record.executionSnapshotJson() == null ? null : readJson(record.executionSnapshotJson()));
  }

  private List<AiReviewJobTimelineItem> buildTimelineItems(
      AiReviewRepository.AiReviewJobTimelineRecord record) {
    java.util.ArrayList<AiReviewJobTimelineItem> items = new java.util.ArrayList<>();
    items.add(new AiReviewJobTimelineItem(
        record.revisionNo(),
        "queue",
        "第 " + record.revisionNo() + " 轮进入队列",
        normalizeFrontendJobStatus(record.jobStatus()),
        null,
        null,
        buildQueueMessage(record),
        formatDateTime(record.createdAt())));

    if (record.startedAt() != null) {
      items.add(new AiReviewJobTimelineItem(
          record.revisionNo(),
          "llm",
          "第 " + record.revisionNo() + " 轮调用模型",
          normalizeFrontendJobStatus(record.jobStatus()),
          null,
          null,
          "开始调用模型生成结构化预审结果",
          formatDateTime(record.startedAt())));
    }

    if ("succeeded".equals(record.jobStatus()) && record.decision() != null && !record.decision().isBlank()) {
      items.add(new AiReviewJobTimelineItem(
          record.revisionNo(),
          "verdict",
          "第 " + record.revisionNo() + " 轮 AI 结论",
          "success",
          record.decision(),
          record.totalScore(),
          buildVerdictMessage(record),
          formatDateTime(record.finishedAt())));
    }

    if ("failed".equals(record.jobStatus())) {
      items.add(new AiReviewJobTimelineItem(
          record.revisionNo(),
          "error",
          "第 " + record.revisionNo() + " 轮预审失败",
          "failed",
          null,
          null,
          record.errorSummary() == null || record.errorSummary().isBlank()
              ? "AI 预审失败，未返回详细错误"
              : normalizeDisplayText(record.errorSummary()),
          formatDateTime(record.finishedAt())));
    }
    return items;
  }

  private String buildQueueMessage(AiReviewRepository.AiReviewJobTimelineRecord record) {
    String retryText = record.retryCount() > 0 ? " · 第 " + record.retryCount() + " 次重试" : "";
    String availableText = record.availableAt() == null ? "" : " · 可执行时间 " + formatDateTime(record.availableAt());
    String cancelText = record.cancelReason() == null || record.cancelReason().isBlank()
        ? ""
        : " · 上次取消原因: " + normalizeDisplayText(record.cancelReason());
    return "进入 AI 预审队列" + retryText + availableText + cancelText;
  }

  private String buildVerdictMessage(AiReviewRepository.AiReviewJobTimelineRecord record) {
    String score = record.totalScore() == null ? "-" : String.format(Locale.ROOT, "%.2f", record.totalScore());
    String comment = record.comment() == null || record.comment().isBlank()
        ? ""
        : " · " + normalizeDisplayText(record.comment());
    return "结论: " + record.decision() + " · 分数 " + score + comment;
  }

  /** 预览 run 模式下，仅对含 context 的 v2 快照做内容与哈希核验；旧快照保持原样读取。 */
  private void validateRunContextSnapshot(JsonNode response, ObjectNode payload) {
    JsonNode parsed = response.path("parsed");
    JsonNode executionSnapshot = parsed.get("executionSnapshot");
    if (executionSnapshot == null || !executionSnapshot.isObject()
        || !executionSnapshot.hasNonNull("context")) {
      return;
    }
    AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(objectMapper);
    snapshots.validate(
        executionSnapshot,
        snapshots.input(payload.path("taskTitle").asText(), payload.get("rawPayload"),
            payload.get("answerJson"), payload.get("schemaSnapshot")),
        payload.get("ruleSnapshot"),
        payload.get("contextSnapshot"),
        parsed.path("modelName").asText(null),
        "preview");
  }

  private ObjectNode buildRawPayload(AiReviewRepository.AiReviewJobPayloadRecord payload) {
    JsonNode parsed = readJson(payload.rawPayloadJson());
    ObjectNode raw = parsed.isObject()
        ? ((ObjectNode) parsed).deepCopy()
        : objectMapper.createObjectNode().put("value", parsed.asText(""));
    raw.put("media_type", payload.mediaType() == null || payload.mediaType().isBlank() ? "text" : payload.mediaType());
    if (payload.mediaUrl() != null && !payload.mediaUrl().isBlank()) {
      raw.put("media_url", payload.mediaUrl());
    }
    if (payload.contentMarkdown() != null && !payload.contentMarkdown().isBlank()) {
      raw.put("content_markdown", payload.contentMarkdown());
    }
    return raw;
  }

  private AiReviewRepository.AiReviewJobRecord lockJob(long jobId) {
    return aiReviewRepository.lockJob(jobId)
        .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "AI_REVIEW_JOB_NOT_FOUND", "ai review job not found"));
  }

  private void ensureFreshRunToken(
      Authentication authentication,
      AiReviewRepository.AiReviewJobRecord job,
      String requestRunToken,
      String action) {
    String current = job.runToken();
    if (current != null && !current.isBlank() && current.equals(requestRunToken)) {
      return;
    }
    AuthenticatedUser operator = requireAiOperator(authentication);
    stateMachineService.audit(
        WorkflowEntityType.AI_REVIEW_JOB,
        job.id(),
        operator,
        resolveOperatorRole(operator),
        "ai_review.stale_writeback_rejected",
        job.status(),
        job.status(),
        "stale ai review " + action + " writeback rejected",
        Map.of("jobId", job.id(), "status", job.status(), "runToken", nullToEmpty(current)),
        Map.of("jobId", job.id(), "status", job.status(), "requestRunToken", nullToEmpty(requestRunToken)),
        null);
    throw new ApiException(
        HttpStatus.CONFLICT,
        "AI_REVIEW_RUN_STALE",
        "ai review job run token is stale");
  }

  private AuthenticatedUser requireAiManager(Authentication authentication) {
    AuthenticatedUser principal = requirePrincipal(authentication);
    if (principal.roles().stream().noneMatch(role -> List.of("owner", "reviewer", "ai_reviewer").contains(role))) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "ai review manager role is required");
    }
    return principal;
  }

  private AuthenticatedUser requireRuleManager(Authentication authentication) {
    AuthenticatedUser principal = requirePrincipal(authentication);
    if (!principal.roles().contains("owner")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "owner role is required to manage ai review rules");
    }
    return principal;
  }

  private AuthenticatedUser requireAiOperator(Authentication authentication) {
    AuthenticatedUser principal = requirePrincipal(authentication);
    if (principal.roles().stream().noneMatch(role -> List.of("system_agent", "ai_reviewer", "reviewer", "owner").contains(role))) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "ai review operator role is required");
    }
    return principal;
  }

  private AuthenticatedUser requirePrincipal(Authentication authentication) {
    if (authentication == null || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    return principal;
  }

  private String resolveOperatorRole(AuthenticatedUser operator) {
    for (String role : List.of("system_agent", "ai_reviewer", "reviewer", "owner")) {
      if (operator.roles().contains(role)) {
        return role;
      }
    }
    return "system_agent";
  }

  private String nullToEmpty(String value) {
    return value == null ? "" : value;
  }

  private String normalizeRuleStatus(String status) {
    if (status == null || status.isBlank()) {
      return "enabled";
    }
    String normalized = status.trim().toLowerCase(Locale.ROOT);
    if (!List.of("enabled", "disabled").contains(normalized)) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE_STATUS", "unsupported rule status");
    }
    return normalized;
  }

  private String normalizeRuleStatusFilter(String status) {
    return status == null || status.isBlank() ? null : normalizeRuleStatus(status);
  }

  private String normalizeJobStatusFilter(String status) {
    if (status == null || status.isBlank()) {
      return null;
    }
    String normalized = status.trim().toLowerCase(Locale.ROOT);
    if ("success".equals(normalized)) {
      normalized = "succeeded";
    }
    if (!List.of("pending", "running", "succeeded", "failed").contains(normalized)) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_JOB_STATUS", "unsupported job status");
    }
    return normalized;
  }

  private String normalizePreviewMode(String mode) {
    String normalized = mode == null ? "" : mode.trim().toLowerCase(Locale.ROOT);
    if (!List.of("preview", "run").contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_PREVIEW_MODE",
          "mode must be preview or run");
    }
    return normalized;
  }

  private int normalizeDashboardDays(Integer days) {
    int normalized = days == null ? 7 : days;
    if (!List.of(7, 30).contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_DASHBOARD_DAYS",
          "dashboard days must be 7 or 30");
    }
    return normalized;
  }

  private String normalizeFrontendJobStatus(String status) {
    return "succeeded".equals(status) ? "success" : status;
  }

  private String normalizeQualityGroupBy(String groupBy) {
    String normalized = groupBy == null ? "" : groupBy.trim().toLowerCase(Locale.ROOT);
    if (!List.of("rule", "task").contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_QUALITY_GROUP_BY",
          "quality groupBy must be rule or task");
    }
    return normalized;
  }

  /** 质量窗口按自然日对齐，与 reviewer / owner 侧现有窗口算法一致；AI 管理员不限作用域。 */
  private AiReviewQualityRepository.QualityFilter qualityWindow(int windowDays, Long taskId, Long ruleId) {
    LocalDateTime endExclusive = LocalDate.now().plusDays(1).atStartOfDay();
    return new AiReviewQualityRepository.QualityFilter(
        endExclusive.minusDays(windowDays), endExclusive, null, null, taskId, ruleId, "", "");
  }

  /** 固定补零为 3×4=12 格，前端不需要处理稀疏数组。 */
  private List<AiQualityMatrixCellResponse> toMatrixCells(
      List<AiReviewQualityRepository.QualityMatrixRecord> cells) {
    Map<String, Long> counts = new HashMap<>();
    for (AiReviewQualityRepository.QualityMatrixRecord cell : cells) {
      counts.put(cell.aiDecision() + "|" + cell.humanDecision(), cell.count());
    }
    List<AiQualityMatrixCellResponse> matrix = new ArrayList<>();
    for (String aiDecision : AiQualityMetrics.AI_DECISIONS) {
      for (String humanDecision : AiQualityMetrics.HUMAN_DECISIONS) {
        matrix.add(new AiQualityMatrixCellResponse(
            aiDecision,
            humanDecision,
            counts.getOrDefault(aiDecision + "|" + humanDecision, 0L)));
      }
    }
    return matrix;
  }

  private double ratio(long value, long total) {
    return total <= 0 ? 0D : (double) value / (double) total;
  }

  private Long parseOptionalLong(String value, String code) {
    if (value == null || value.isBlank()) {
      return null;
    }
    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, code, "id format is invalid");
    }
  }

  private List<Long> parseJobIds(List<String> values) {
    if (values == null || values.isEmpty()) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_JOB_IDS", "jobIds are required");
    }
    return values.stream()
        .filter(value -> value != null && !value.isBlank())
        .distinct()
        .map(value -> parseOptionalLong(value, "INVALID_AI_REVIEW_JOB_ID"))
        .toList();
  }

  private List<AiReviewDimension> readDimensions(String json) {
    try {
      return normalizeDimensionsToHundredScale(objectMapper.readValue(json, DIMENSION_LIST));
    } catch (JsonProcessingException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "rule dimensions are invalid");
    }
  }

  private String writeDimensions(List<AiReviewDimension> dimensions) {
    try {
      return objectMapper.writeValueAsString(normalizeDimensionsToHundredScale(dimensions));
    } catch (JsonProcessingException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "rule dimensions cannot be serialized");
    }
  }

  private List<AiReviewDimension> normalizeDimensionsToHundredScale(List<AiReviewDimension> dimensions) {
    if (dimensions == null || dimensions.isEmpty()) {
      return List.of();
    }
    return dimensions.stream()
        .map(dimension -> new AiReviewDimension(
            dimension.key(),
            dimension.label(),
            dimension.weight(),
            DEFAULT_DIMENSION_MAX_SCORE))
        .toList();
  }

  private ObjectNode normalizeRuleSnapshot(String ruleSnapshotJson) {
    JsonNode parsed = readJson(ruleSnapshotJson);
    ObjectNode snapshot = parsed.isObject()
        ? ((ObjectNode) parsed).deepCopy()
        : objectMapper.createObjectNode();
    String promptTemplate = snapshot.path("promptTemplate").asText("");
    if (!promptTemplate.isBlank()) {
      promptTemplate = normalizeDisplayText(promptTemplate);
      snapshot.put("promptTemplate", promptTemplate
          .replace("每项 0~5", "每项 0~100")
          .replace("每项 0-5", "每项 0-100")
          .replace("0~5 分", "0~100 分")
          .replace("0-5 分", "0-100 分"));
    }
    normalizeSnapshotTextField(snapshot, "name");
    normalizeSnapshotTextField(snapshot, "scopeTaskTitle");
    JsonNode dimensions = snapshot.path("dimensions");
    if (dimensions.isArray()) {
      try {
        List<AiReviewDimension> normalized = normalizeDimensionsToHundredScale(
            objectMapper.readValue(objectMapper.treeAsTokens(dimensions), DIMENSION_LIST));
        snapshot.set("dimensions", objectMapper.valueToTree(normalizeDimensionsText(normalized)));
      } catch (Exception exception) {
        throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_RULE", "rule dimensions are invalid");
      }
    }
    boolean defaultQualityRule = "默认质量预审规则".equals(snapshot.path("name").asText(""));
    double passThreshold = snapshot.path("passThreshold").asDouble(0);
    if (defaultQualityRule) {
      snapshot.put("passThreshold", DEFAULT_PASS_THRESHOLD);
    } else if (passThreshold > 0 && passThreshold <= 5) {
      snapshot.put("passThreshold", passThreshold * 20);
    } else if (passThreshold <= 0 || passThreshold > DEFAULT_DIMENSION_MAX_SCORE) {
      snapshot.put("passThreshold", DEFAULT_PASS_THRESHOLD);
    }

    double needHumanThreshold = snapshot.path("needHumanThreshold").asDouble(0);
    if (defaultQualityRule) {
      snapshot.put("needHumanThreshold", DEFAULT_NEED_HUMAN_THRESHOLD);
    } else if (needHumanThreshold > 0 && needHumanThreshold <= 5) {
      snapshot.put("needHumanThreshold", needHumanThreshold * 20);
    } else if (needHumanThreshold <= 0 || needHumanThreshold > DEFAULT_DIMENSION_MAX_SCORE) {
      snapshot.put("needHumanThreshold", DEFAULT_NEED_HUMAN_THRESHOLD);
    }
    return snapshot;
  }

  private Map<String, Double> readMap(String json) {
    if (json == null || json.isBlank()) {
      return Map.of();
    }
    try {
      return objectMapper.readValue(json, SCORE_MAP);
    } catch (JsonProcessingException exception) {
      return Map.of();
    }
  }

  private List<String> readStringList(String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    try {
      return objectMapper.readValue(json, STRING_LIST);
    } catch (JsonProcessingException exception) {
      return List.of();
    }
  }

  private JsonNode readJson(String json) {
    if (json == null || json.isBlank()) {
      return objectMapper.createObjectNode();
    }
    try {
      return objectMapper.readTree(json);
    } catch (JsonProcessingException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "stored json is invalid");
    }
  }

  private String writeJson(JsonNode node) {
    try {
      return objectMapper.writeValueAsString(node);
    } catch (JsonProcessingException exception) {
      throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_JSON", "json cannot be serialized");
    }
  }

  private String writeNullableJson(JsonNode node) {
    if (node == null || node.isNull()) {
      return null;
    }
    return writeJson(node);
  }

  private void normalizeSnapshotTextField(ObjectNode snapshot, String fieldName) {
    JsonNode value = snapshot.get(fieldName);
    if (value != null && value.isTextual()) {
      snapshot.put(fieldName, normalizeDisplayText(value.asText()));
    }
  }

  private List<AiReviewDimension> normalizeDimensionsText(List<AiReviewDimension> dimensions) {
    return dimensions.stream()
        .map(dimension -> new AiReviewDimension(
            dimension.key(),
            normalizeDisplayText(dimension.label()),
            dimension.weight(),
            dimension.maxScore()))
        .toList();
  }

  private List<String> normalizeDisplayTexts(List<String> values) {
    return values.stream()
        .map(this::normalizeDisplayText)
        .toList();
  }

  private String normalizeDisplayText(String value) {
    return AiReviewTextNormalizer.repairUtf8Mojibake(value);
  }

  private String formatDateTime(LocalDateTime dateTime) {
    return dateTime == null ? "" : DATE_TIME.format(dateTime);
  }

  private record ValidRuleInput(
      String name,
      Long scopeTaskId,
      String promptTemplate,
      String dimensionsJson,
      double passThreshold,
      double needHumanThreshold,
      int maxRetry,
      int retryBackoffSec,
      String status) {}

  private record RetryPolicy(int maxRetry, int retryBackoffSec) {}
}
