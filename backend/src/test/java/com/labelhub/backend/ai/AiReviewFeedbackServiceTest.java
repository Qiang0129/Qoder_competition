package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.task.PageResponse;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

/** Owner API 契约：权限、筛选枚举、分页、gold 防回流。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewFeedbackServiceTest {

  private static final long SAMPLE_ID = 55L;

  @Mock
  private AiReviewFeedbackRepository repository;

  private AiReviewFeedbackService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewFeedbackService(repository, new ObjectMapper());
  }

  @Test
  void listSamplesRequiresOwnerRole() {
    assertThatThrownBy(() -> service.listSamples(reviewerAuth(), null, null, null, 1, 20))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
          assertThat(exception.getCode()).isEqualTo("FORBIDDEN");
        });
    verify(repository, never()).countSamples(any(), any(), any());
  }

  @Test
  void listSamplesRejectsInvalidTaskId() {
    assertThatThrownBy(() -> service.listSamples(ownerAuth(), "abc", null, null, 1, 20))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
          assertThat(exception.getCode()).isEqualTo("INVALID_TASK_ID");
        });
  }

  @Test
  void listSamplesRejectsInvalidErrorType() {
    assertThatThrownBy(() -> service.listSamples(ownerAuth(), "9", "GUESS", null, 1, 20))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_FEEDBACK_ERROR_TYPE"));
  }

  @Test
  void listSamplesRejectsInvalidRole() {
    assertThatThrownBy(() -> service.listSamples(ownerAuth(), "9", null, "eval", 1, 20))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_FEEDBACK_ROLE"));
  }

  @Test
  void listSamplesPaginatesAndMapsSummary() {
    when(repository.countSamples(9L, "FALSE_PASS", null)).thenReturn(21L);
    when(repository.listSamples(9L, "FALSE_PASS", null, 20, 20L))
        .thenReturn(List.of(summary(1L), summary(2L)));

    PageResponse<AiReviewFeedbackSampleListResponse> page =
        service.listSamples(ownerAuth(), "9", "FALSE_PASS", null, 2, 20);

    assertThat(page.total()).isEqualTo(21L);
    assertThat(page.page()).isEqualTo(2);
    assertThat(page.pageSize()).isEqualTo(20);
    assertThat(page.items()).hasSize(2);
    AiReviewFeedbackSampleListResponse first = page.items().get(0);
    assertThat(first.sampleId()).isEqualTo("1");
    assertThat(first.humanDecision()).isEqualTo("approve");
    assertThat(first.reasonSummary()).isEqualTo("理由");
    assertThat(first.errorTypes()).containsExactly("FALSE_PASS");
  }

  @Test
  void listSamplesClampsPageSizeTo100() {
    when(repository.countSamples(null, null, null)).thenReturn(0L);

    PageResponse<AiReviewFeedbackSampleListResponse> page =
        service.listSamples(ownerAuth(), null, null, null, 1, 500);

    assertThat(page.pageSize()).isEqualTo(100);
    verify(repository).listSamples(isNull(), isNull(), isNull(), eq(100), eq(0L));
  }

  @Test
  void getSampleReturns404WhenMissing() {
    when(repository.findSample(SAMPLE_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.getSample(ownerAuth(), SAMPLE_ID))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_FEEDBACK_SAMPLE_NOT_FOUND");
        });
  }

  @Test
  void updateRoleRejectsInvalidRole() {
    assertThatThrownBy(() -> service.updateRole(ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("eval")))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_FEEDBACK_ROLE"));
  }

  @Test
  void updateRoleRejectsGoldToTraining() {
    when(repository.lockRole(SAMPLE_ID)).thenReturn(Optional.of("gold"));

    assertThatThrownBy(() -> service.updateRole(
        ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("training")))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_GOLD_RESERVED");
        });
    verify(repository, never()).updateRole(anyLong(), any());
  }

  @Test
  void updateRoleRejectsGoldToExcluded() {
    when(repository.lockRole(SAMPLE_ID)).thenReturn(Optional.of("gold"));

    assertThatThrownBy(() -> service.updateRole(
        ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("excluded")))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_GOLD_RESERVED"));
  }

  @Test
  void updateRoleKeepsGoldWhenRequestingGold() {
    when(repository.lockRole(SAMPLE_ID)).thenReturn(Optional.of("gold"));
    when(repository.findSample(SAMPLE_ID)).thenReturn(Optional.of(detail("gold")));

    AiReviewFeedbackSampleDetailResponse response = service.updateRole(
        ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("gold"));

    assertThat(response.datasetRole()).isEqualTo("gold");
    verify(repository, never()).updateRole(anyLong(), any());
  }

  @Test
  void updateRoleMovesTrainingToGoldAndReturnsLatestSample() {
    when(repository.lockRole(SAMPLE_ID)).thenReturn(Optional.of("training"));
    when(repository.findSample(SAMPLE_ID)).thenReturn(Optional.of(detail("gold")));

    AiReviewFeedbackSampleDetailResponse response = service.updateRole(
        ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("gold"));

    assertThat(response.datasetRole()).isEqualTo("gold");
    verify(repository).updateRole(SAMPLE_ID, "gold");
  }

  @Test
  void updateRoleMovesTrainingToExcluded() {
    when(repository.lockRole(SAMPLE_ID)).thenReturn(Optional.of("training"));
    when(repository.findSample(SAMPLE_ID)).thenReturn(Optional.of(detail("excluded")));

    AiReviewFeedbackSampleDetailResponse response = service.updateRole(
        ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("excluded"));

    assertThat(response.datasetRole()).isEqualTo("excluded");
    verify(repository).updateRole(SAMPLE_ID, "excluded");
  }

  @Test
  void updateRoleSameRoleDoesNotWrite() {
    when(repository.lockRole(SAMPLE_ID)).thenReturn(Optional.of("excluded"));
    when(repository.findSample(SAMPLE_ID)).thenReturn(Optional.of(detail("excluded")));

    AiReviewFeedbackSampleDetailResponse response = service.updateRole(
        ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("excluded"));

    assertThat(response.datasetRole()).isEqualTo("excluded");
    verify(repository, never()).updateRole(anyLong(), any());
  }

  @Test
  void updateRoleReturns404WhenLockFindsNoRow() {
    when(repository.lockRole(SAMPLE_ID)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.updateRole(
        ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("gold")))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_FEEDBACK_SAMPLE_NOT_FOUND");
        });
    verify(repository, never()).updateRole(anyLong(), any());
    verify(repository, never()).findSample(anyLong());
  }

  @Test
  void updateRoleRequiresOwner() {
    assertThatThrownBy(() -> service.updateRole(reviewerAuth(), SAMPLE_ID,
        new AiReviewFeedbackRoleRequest("gold")))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
  }

  @Test
  void getSampleMapsImmutableDetailBody() {
    when(repository.findSample(SAMPLE_ID)).thenReturn(Optional.of(detail("training")));

    AiReviewFeedbackSampleDetailResponse detail = service.getSample(ownerAuth(), SAMPLE_ID);

    assertThat(detail.sampleId()).isEqualTo("55");
    assertThat(detail.humanDecision()).isEqualTo("approve");
    assertThat(detail.originalAnswer().path("city").asText()).isEqualTo("北京");
    assertThat(detail.fieldChanges().isArray()).isTrue();
    assertThat(detail.inputSource()).isEqualTo("human_review_capture");
    assertThat(detail.aiResultSnapshot()).isNull();
  }

  @Test
  void updateRoleResponseShapeMatchesDetail() {
    when(repository.lockRole(SAMPLE_ID)).thenReturn(Optional.of("training"));
    when(repository.findSample(SAMPLE_ID)).thenReturn(Optional.of(detail("gold")));

    AiReviewFeedbackSampleDetailResponse response = service.updateRole(
        ownerAuth(), SAMPLE_ID, new AiReviewFeedbackRoleRequest("gold"));

    // 用途标记接口与详情返回同一 DTO，JSON 字段保持一致。
    assertThat(response).isInstanceOf(AiReviewFeedbackSampleDetailResponse.class);
    assertThat(response.roundNo()).isEqualTo(1);
    assertThat(response.reviewerName()).isEqualTo("审核员");
  }

  private AiReviewFeedbackRepository.FeedbackSampleRecord summary(long id) {
    return new AiReviewFeedbackRepository.FeedbackSampleRecord(
        id, 77L, 22L, 8L, 5L, 9L, "任务", 11L, 7L, 3, "规则",
        "approve", "理由", "[\"FALSE_PASS\"]", "human_review_capture", "training",
        "PASS", 90.0, LocalDateTime.of(2026, 11, 20, 10, 0));
  }

  private AiReviewFeedbackRepository.FeedbackSampleDetailRecord detail(String role) {
    return new AiReviewFeedbackRepository.FeedbackSampleDetailRecord(
        SAMPLE_ID, 77L, 22L, 8L, 5L, 9L, "任务", 11L, 7L, 3, "规则",
        "approve", "理由", "[\"AGREEMENT\"]",
        "{\"city\":\"北京\"}", null, "[\"city\"]",
        "{\"input\":{}}", null, "human_review_capture", role,
        LocalDateTime.of(2026, 11, 20, 10, 0), 1, "审核员", "标注员");
  }

  private static Authentication ownerAuth() {
    AuthenticatedUser owner = new AuthenticatedUser(1L, "owner", "Owner", List.of("owner"), List.of());
    return new UsernamePasswordAuthenticationToken(owner, null, List.of());
  }

  private static Authentication reviewerAuth() {
    AuthenticatedUser reviewer = new AuthenticatedUser(2L, "reviewer", "Reviewer", List.of("reviewer"), List.of());
    return new UsernamePasswordAuthenticationToken(reviewer, null, List.of());
  }
}
