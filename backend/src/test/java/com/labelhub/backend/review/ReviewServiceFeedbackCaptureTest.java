package com.labelhub.backend.review;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.ai.AiReviewFeedbackCaptureService;
import com.labelhub.backend.annotation.AnswerValidationService;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.StateMachineService;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

/** ReviewService wrapper：三种终态裁决采集，escalate 只落 review 不采集。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ReviewServiceFeedbackCaptureTest {

  private static final long ANNOTATION_ID = 22L;
  private static final long ASSIGNMENT_ID = 8L;
  private static final long REVIEWER_ID = 3L;

  @Mock
  private ReviewRepository reviewRepository;

  @Mock
  private StateMachineService stateMachineService;

  @Mock
  private AnswerValidationService answerValidationService;

  @Mock
  private AiReviewFeedbackCaptureService captureService;

  private ReviewService service;

  @BeforeEach
  void setUp() {
    service = new ReviewService(
        reviewRepository, stateMachineService, new ObjectMapper(), answerValidationService, captureService);
    when(reviewRepository.lockAnnotationState(ANNOTATION_ID))
        .thenReturn(Optional.of(state("reviewing")));
    when(reviewRepository.canReviewerAccessAnnotation(REVIEWER_ID, ANNOTATION_ID)).thenReturn(true);
    when(reviewRepository.nextReviewRound(ANNOTATION_ID)).thenReturn(2);
    when(reviewRepository.findTaskIdByAssignment(ASSIGNMENT_ID)).thenReturn(9L);
    // 提交裁决后需要回读标注渲染响应；本轮 wrapper 测试只需要 capture 交互，返回最小可用记录。
    when(reviewRepository.findAnnotation(anyLong())).thenReturn(Optional.of(annotationRecord()));
    when(reviewRepository.listAssignmentReviewTimeline(anyLong())).thenReturn(List.of());
  }

  @Test
  void approveCapturesFeedbackSampleInSameFlow() {
    service.submitDecision(reviewerAuth(), ANNOTATION_ID,
        new ReviewDecisionRequest("APPROVE", "通过", null, null, null));

    verify(reviewRepository).createHumanReview(ANNOTATION_ID, REVIEWER_ID, 2, "approve", "通过", null);
    // 采集只传冻结上下文；人工审核时刻由采集侧从 human_reviews.created_at 读取。
    verify(captureService).capture(
        REVIEWER_ID, 2, ANNOTATION_ID, ASSIGNMENT_ID, 4L, 9L,
        "{\"city\":\"北京\"}");
  }

  @Test
  void returnCapturesFeedbackSampleInSameFlow() {
    service.submitDecision(reviewerAuth(), ANNOTATION_ID,
        new ReviewDecisionRequest("RETURN", "字段错误", null, null, null));

    verify(reviewRepository).createHumanReview(ANNOTATION_ID, REVIEWER_ID, 2, "return", "字段错误", null);
    verify(captureService).capture(
        REVIEWER_ID, 2, ANNOTATION_ID, ASSIGNMENT_ID, 4L, 9L,
        "{\"city\":\"北京\"}");
  }

  @Test
  void escalateSkipsFeedbackCapture() {
    service.submitDecision(reviewerAuth(), ANNOTATION_ID,
        new ReviewDecisionRequest("ESCALATE", "有争议", null, null, null));

    verify(reviewRepository).createHumanReview(ANNOTATION_ID, REVIEWER_ID, 2, "escalate", "有争议", null);
    verify(captureService, never()).capture(anyLong(), org.mockito.ArgumentMatchers.anyInt(),
        anyLong(), anyLong(), anyLong(), anyLong(), any());
  }

  @Test
  void reviseWithoutAnswerIsRejectedBeforeCapture() {
    // revise 需要 answerJson；缺答案走 400，不进入采集。
    assertThatThrownBy(() -> service.submitDecision(reviewerAuth(), ANNOTATION_ID,
        new ReviewDecisionRequest("REVISE", "改字段", null, null, null)))
        .isInstanceOf(ApiException.class);

    verify(captureService, never()).capture(anyLong(), org.mockito.ArgumentMatchers.anyInt(),
        anyLong(), anyLong(), anyLong(), anyLong(), any());
  }

  /** 最小可用标注记录：字段取值只为通过 toAnnotationResponse，不参与断言。 */
  private ReviewRepository.AnnotationReviewRecord annotationRecord() {
    return new ReviewRepository.AnnotationReviewRecord(
        ANNOTATION_ID, ASSIGNMENT_ID, 4L, 9L, "任务", "text",
        1, 6L, "标注员", null, "{\"fields\":[]}",
        "{\"city\":\"北京\"}", null, "{\"text\":\"题目\"}",
        "accepted", 1, "approve", false,
        11L, null, "PASS", "{\"accuracy\":90}", 90.0, "ok",
        "[]", "[]", "[]", null, "model", "规则", "3",
        "理由", null, "审核员");
  }

  private ReviewRepository.AnnotationStateRecord state(String status) {
    return new ReviewRepository.AnnotationStateRecord(
        ANNOTATION_ID, ASSIGNMENT_ID, 4L, 6L, "{\"fields\":[]}",
        "{\"city\":\"北京\"}", 1, status, "submitted", null);
  }

  private static Authentication reviewerAuth() {
    AuthenticatedUser reviewer = new AuthenticatedUser(
        REVIEWER_ID, "reviewer", "Reviewer", List.of("reviewer"), List.of());
    return new UsernamePasswordAuthenticationToken(reviewer, null, List.of());
  }
}
