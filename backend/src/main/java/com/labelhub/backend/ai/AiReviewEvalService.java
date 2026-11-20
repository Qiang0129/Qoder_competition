package com.labelhub.backend.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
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
  private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};

  private final AiReviewEvalRepository evalRepository;
  private final AiReviewRepository aiReviewRepository;
  private final AiReviewEvalExecutor evalExecutor;
  private final ObjectMapper objectMapper;

  public AiReviewEvalService(
      AiReviewEvalRepository evalRepository,
      AiReviewRepository aiReviewRepository,
      AiReviewEvalExecutor evalExecutor,
      ObjectMapper objectMapper) {
    this.evalRepository = evalRepository;
    this.aiReviewRepository = aiReviewRepository;
    this.evalExecutor = evalExecutor;
    this.objectMapper = objectMapper;
  }

  @Transactional
  public AiReviewEvalRunResponse createEvaluation(
      Authentication authentication,
      long ruleId,
      AiReviewEvalCreateRequest request) {
    AuthenticatedUser operator = requireOwner(authentication);
    int baselineVersion = requireVersion(request == null ? null : request.baselineVersion());
    int candidateVersion = requireVersion(request == null ? null : request.candidateVersion());
    if (baselineVersion == candidateVersion) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_EVAL_VERSIONS",
          "baseline and candidate versions must be different");
    }
    requireRuleVersion(ruleId, baselineVersion);
    requireRuleVersion(ruleId, candidateVersion);

    long taskId = parseTaskId(request == null ? null : request.taskId());
    aiReviewRepository.findBatchTaskContext(taskId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_EVAL_TASK_NOT_FOUND",
            "evaluation task not found"));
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
    for (AiReviewEvalRepository.EvalSampleRecord sample : samples) {
      evalRepository.createItem(runId, sample.annotationId(), ruleId, baselineVersion);
      evalRepository.createItem(runId, sample.annotationId(), ruleId, candidateVersion);
    }
    submitAfterCommit(runId);
    return toRunResponse(evalRepository.findRun(runId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.INTERNAL_SERVER_ERROR,
            "AI_REVIEW_EVAL_RUN_NOT_FOUND",
            "evaluation run was not created")));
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
    Map<Long, String> humanDecisions = evalRepository.findLatestHumanDecisions(runId);
    List<AiReviewEvalItemResponse> items = evalRepository.listItems(runId).stream()
        .map(item -> toItemResponse(item, humanDecisions.get(item.annotationId())))
        .toList();
    return new AiReviewEvalDetailResponse(toRunResponse(run), items);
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

  private void requireRuleVersion(long ruleId, int version) {
    aiReviewRepository.findRuleVersion(ruleId, version)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_RULE_VERSION_NOT_FOUND",
            "ai review rule version not found"));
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

  private AiReviewEvalRunResponse toRunResponse(AiReviewEvalRepository.EvalRunRecord run) {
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
        formatDateTime(run.finishedAt()));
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
