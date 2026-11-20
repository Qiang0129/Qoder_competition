package com.labelhub.backend.ai;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.task.PageResponse;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Owner 侧反馈样本查询与用途标记。
 *
 * <p>权限：全部 requireOwner，未授权用户不得读取标注正文。列表仅摘要；
 * gold 样本不可回 training（AI_REVIEW_GOLD_RESERVED），training/excluded 可互换或转 gold。
 */
@Service
public class AiReviewFeedbackService {

  private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
  private static final TypeReference<List<String>> STRING_LIST = new TypeReference<>() {};
  private static final int REASON_SUMMARY_MAX = 120;
  private static final List<String> ERROR_TYPE_ENUM = List.of(
      AiReviewFeedbackCaptureService.ERROR_FALSE_REJECT,
      AiReviewFeedbackCaptureService.ERROR_FALSE_PASS,
      AiReviewFeedbackCaptureService.ERROR_FIELD_CORRECTION,
      AiReviewFeedbackCaptureService.ERROR_AGREEMENT,
      AiReviewFeedbackCaptureService.ERROR_NO_AI_REFERENCE,
      AiReviewFeedbackCaptureService.ERROR_UNCLASSIFIED);
  private static final List<String> ROLE_ENUM = List.of("training", "gold", "excluded");

  private final AiReviewFeedbackRepository feedbackRepository;
  private final ObjectMapper objectMapper;

  public AiReviewFeedbackService(
      AiReviewFeedbackRepository feedbackRepository,
      ObjectMapper objectMapper) {
    this.feedbackRepository = feedbackRepository;
    this.objectMapper = objectMapper;
  }

  public PageResponse<AiReviewFeedbackSampleListResponse> listSamples(
      Authentication authentication,
      String taskId,
      String errorType,
      String role,
      Integer page,
      Integer pageSize) {
    requireOwner(authentication);
    Long parsedTaskId = parseTaskId(taskId);
    String normalizedErrorType = normalizeErrorType(errorType);
    String normalizedRole = normalizeRoleFilter(role);
    int safePage = page == null || page < 1 ? 1 : page;
    int safePageSize = pageSize == null || pageSize < 1 ? 20 : Math.min(pageSize, 100);
    long total = feedbackRepository.countSamples(parsedTaskId, normalizedErrorType, normalizedRole);
    List<AiReviewFeedbackSampleListResponse> items = feedbackRepository
        .listSamples(
            parsedTaskId, normalizedErrorType, normalizedRole, safePageSize, (safePage - 1L) * safePageSize)
        .stream()
        .map(this::toListResponse)
        .toList();
    return new PageResponse<>(items, safePage, safePageSize, total);
  }

  public AiReviewFeedbackSampleDetailResponse getSample(Authentication authentication, long sampleId) {
    requireOwner(authentication);
    return feedbackRepository.findSample(sampleId)
        .map(this::toDetailResponse)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_FEEDBACK_SAMPLE_NOT_FOUND",
            "feedback sample not found"));
  }

  @Transactional
  public AiReviewFeedbackSampleDetailResponse updateRole(
      Authentication authentication,
      long sampleId,
      AiReviewFeedbackRoleRequest request) {
    requireOwner(authentication);
    String role = normalizeRoleRequest(request == null ? null : request.role());
    // 先锁单行角色再判断迁移，防止并发把 gold 改判或重复写。
    String currentRole = feedbackRepository.lockRole(sampleId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_FEEDBACK_SAMPLE_NOT_FOUND",
            "feedback sample not found"));
    if ("gold".equals(currentRole) && !"gold".equals(role)) {
      // gold 不可回流 training/excluded，防止评测数据泄漏。
      throw new ApiException(
          HttpStatus.CONFLICT,
          "AI_REVIEW_GOLD_RESERVED",
          "gold feedback sample cannot be moved back to training or excluded");
    }
    if (!role.equals(currentRole)) {
      feedbackRepository.updateRole(sampleId, role);
    }
    return feedbackRepository.findSample(sampleId)
        .map(this::toDetailResponse)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "AI_REVIEW_FEEDBACK_SAMPLE_NOT_FOUND",
            "feedback sample not found"));
  }

  private AiReviewFeedbackSampleListResponse toListResponse(
      AiReviewFeedbackRepository.FeedbackSampleRecord record) {
    return new AiReviewFeedbackSampleListResponse(
        Long.toString(record.id()),
        Long.toString(record.humanReviewId()),
        Long.toString(record.annotationId()),
        Long.toString(record.assignmentId()),
        Long.toString(record.itemId()),
        Long.toString(record.taskId()),
        normalizeText(record.taskTitle()),
        record.sourceJobId() == null ? null : Long.toString(record.sourceJobId()),
        record.ruleId() == null ? null : Long.toString(record.ruleId()),
        record.ruleVersion(),
        normalizeText(record.ruleName()),
        record.humanDecision(),
        summarizeReason(record.reason()),
        readStringList(record.errorTypesJson()),
        record.inputSource(),
        record.datasetRole(),
        record.aiDecision(),
        record.aiTotalScore(),
        formatDateTime(record.createdAt()));
  }

  private AiReviewFeedbackSampleDetailResponse toDetailResponse(
      AiReviewFeedbackRepository.FeedbackSampleDetailRecord record) {
    return new AiReviewFeedbackSampleDetailResponse(
        Long.toString(record.id()),
        Long.toString(record.humanReviewId()),
        record.roundNo(),
        Long.toString(record.annotationId()),
        Long.toString(record.assignmentId()),
        Long.toString(record.itemId()),
        Long.toString(record.taskId()),
        normalizeText(record.taskTitle()),
        record.sourceJobId() == null ? null : Long.toString(record.sourceJobId()),
        record.ruleId() == null ? null : Long.toString(record.ruleId()),
        record.ruleVersion(),
        normalizeText(record.ruleName()),
        record.humanDecision(),
        normalizeText(record.reason()),
        readStringList(record.errorTypesJson()),
        readJson(record.originalAnswerJson()),
        readJson(record.correctedAnswerJson()),
        readJson(record.fieldChangesJson()),
        readJson(record.inputSnapshotJson()),
        readJson(record.aiResultSnapshotJson()),
        record.inputSource(),
        record.datasetRole(),
        normalizeText(record.reviewerName()),
        normalizeText(record.labelerName()),
        formatDateTime(record.createdAt()));
  }

  private Long parseTaskId(String taskId) {
    if (taskId == null || taskId.isBlank() || "all".equalsIgnoreCase(taskId)) {
      return null;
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

  private String normalizeErrorType(String errorType) {
    if (errorType == null || errorType.isBlank() || "all".equalsIgnoreCase(errorType)) {
      return null;
    }
    String normalized = errorType.trim().toUpperCase(Locale.ROOT);
    if (!ERROR_TYPE_ENUM.contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_FEEDBACK_ERROR_TYPE",
          "unsupported feedback error type");
    }
    return normalized;
  }

  private String normalizeRoleFilter(String role) {
    if (role == null || role.isBlank() || "all".equalsIgnoreCase(role)) {
      return null;
    }
    String normalized = role.trim().toLowerCase(Locale.ROOT);
    if (!ROLE_ENUM.contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_FEEDBACK_ROLE",
          "unsupported feedback dataset role");
    }
    return normalized;
  }

  private String normalizeRoleRequest(String role) {
    if (role == null || role.isBlank()) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_FEEDBACK_ROLE",
          "dataset role is required");
    }
    String normalized = role.trim().toLowerCase(Locale.ROOT);
    if (!ROLE_ENUM.contains(normalized)) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_AI_REVIEW_FEEDBACK_ROLE",
          "unsupported feedback dataset role");
    }
    return normalized;
  }

  /** 列表 reason 只保留摘要，避免把监督正文全文写入列表响应。 */
  private String summarizeReason(String reason) {
    String normalized = normalizeText(reason);
    if (normalized == null || normalized.length() <= REASON_SUMMARY_MAX) {
      return normalized;
    }
    return normalized.substring(0, REASON_SUMMARY_MAX) + "…";
  }

  private String normalizeText(String value) {
    return value == null || value.isBlank() ? null : AiReviewTextNormalizer.repairUtf8Mojibake(value);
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

  private List<String> readStringList(String json) {
    if (json == null || json.isBlank()) {
      return List.of();
    }
    try {
      List<String> values = objectMapper.readValue(json, STRING_LIST);
      return values == null ? List.of() : List.copyOf(values);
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
