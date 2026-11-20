package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.annotation.AnnotationRepository;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.StateMachineService;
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

/** 租约、心跳与错误分类重试的服务层契约。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewServiceLeaseTest {

  private static final long JOB_ID = 11L;
  private static final long ANNOTATION_ID = 22L;
  private static final String RUN_TOKEN = "run-token";
  private static final String RULE_SNAPSHOT = "{\"maxRetry\":2,\"retryBackoffSec\":30}";

  @Mock
  private AiReviewRepository repository;

  @Mock
  private AiReviewQualityRepository qualityRepository;

  @Mock
  private AnnotationRepository annotationRepository;

  @Mock
  private AiReviewPreviewClient previewClient;

  @Mock
  private StateMachineService stateMachineService;

  @Mock
  private AiReviewFewShotRetriever fewShotRetriever;

  private AiReviewProperties properties;
  private AiReviewService service;

  @BeforeEach
  void setUp() {
    properties = new AiReviewProperties();
    service = new AiReviewService(
        repository,
        qualityRepository,
        annotationRepository,
        previewClient,
        stateMachineService,
        new ObjectMapper(),
        properties,
        fewShotRetriever);
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(job("running", RUN_TOKEN, 0, 0)));
  }

  @Test
  void claimNextSetsLeaseWhenAgentSupportsHeartbeat() {
    stubClaim();

    service.claimNext(agentAuth(), new AiReviewJobClaimRequest(true));

    verify(repository).markRunning(eq(JOB_ID), anyString(), eq(90));
  }

  @Test
  void claimNextLeavesLeaseNullForLegacyAgent() {
    stubClaim();

    // 老 agent 不发 body：不设租约，回收器天然跳过，滚动升级期间不会被误回收。
    service.claimNext(agentAuth(), null);
    service.claimNext(agentAuth(), new AiReviewJobClaimRequest(false));

    verify(repository, times(2)).markRunning(eq(JOB_ID), anyString(), isNull());
  }

  @Test
  void heartbeatRenewsLeaseWithoutAudit() {
    AiReviewJobResponse response = service.heartbeat(agentAuth(), JOB_ID, new AiReviewHeartbeatRequest(RUN_TOKEN));

    verify(repository).renewLease(JOB_ID, 90);
    verifyNoInteractions(stateMachineService);
    assertThat(response.jobId()).isEqualTo(Long.toString(JOB_ID));
  }

  @Test
  void heartbeatRejectsStaleRunToken() {
    assertThatThrownBy(() -> service.heartbeat(agentAuth(), JOB_ID, new AiReviewHeartbeatRequest("old-token")))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RUN_STALE");
        });
    verify(repository, never()).renewLease(anyLong(), anyInt());
  }

  @Test
  void heartbeatRejectsJobThatIsNotRunning() {
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(job("pending", null, 0, 0)));

    assertThatThrownBy(() -> service.heartbeat(agentAuth(), JOB_ID, new AiReviewHeartbeatRequest(RUN_TOKEN)))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_JOB_NOT_RUNNING"));
    verify(repository, never()).renewLease(anyLong(), anyInt());
  }

  @Test
  void nonRetryableFailureFallsBackToHumanWithoutRetry() {
    service.fail(agentAuth(), JOB_ID, new AiReviewFailRequest(RUN_TOKEN, "AGENT_AUTH_FAILED: bad key", false));

    verify(repository).markFailed(JOB_ID, "AGENT_AUTH_FAILED: bad key");
    verify(repository).updateAnnotationStatusIfCurrent(ANNOTATION_ID, "ai_reviewing", "reviewing");
    verify(repository, never()).retry(anyLong(), anyInt());
  }

  @Test
  void infersNonRetryableFromErrorSummaryPrefixWhenAgentOmitsFlag() {
    service.fail(agentAuth(), JOB_ID, new AiReviewFailRequest(RUN_TOKEN, "AGENT_INPUT_TOO_LARGE: answer 超限", null));

    verify(repository).updateAnnotationStatusIfCurrent(ANNOTATION_ID, "ai_reviewing", "reviewing");
    verify(repository, never()).retry(anyLong(), anyInt());
  }

  @Test
  void retryableFailureStillUsesRuleRetryBudget() {
    service.fail(agentAuth(), JOB_ID, new AiReviewFailRequest(RUN_TOKEN, "AGENT_TIMEOUT: timed out", true));

    verify(repository).retry(JOB_ID, 30);
    verify(repository, never()).updateAnnotationStatusIfCurrent(anyLong(), anyString(), anyString());
  }

  @Test
  void unknownErrorSummaryDefaultsToRetryable() {
    service.fail(agentAuth(), JOB_ID, new AiReviewFailRequest(RUN_TOKEN, "LLM_CALL_FAILED: boom", null));

    verify(repository).retry(JOB_ID, 30);
  }

  private void stubClaim() {
    when(repository.findNextPendingJob()).thenReturn(Optional.of(job("pending", null, 0, 0)));
    when(repository.findJobPayload(JOB_ID)).thenReturn(Optional.of(new AiReviewRepository.AiReviewJobPayloadRecord(
        JOB_ID, ANNOTATION_ID, 33L, "标注质量校验", "{\"stem\":\"题干\"}", "text", null, null,
        "{\"answer\":\"A\"}", "{\"fields\":[]}", RULE_SNAPSHOT)));
  }

  private static AiReviewRepository.AiReviewJobRecord job(
      String status, String runToken, int retryCount, int reclaimCount) {
    LocalDateTime now = LocalDateTime.of(2026, 11, 11, 10, 0);
    return new AiReviewRepository.AiReviewJobRecord(
        JOB_ID, ANNOTATION_ID, 1, 33L, "标注质量校验", 1, 5, 7L, "默认质量预审规则", RULE_SNAPSHOT,
        status, runToken, retryCount, reclaimCount, null, null,
        now, now, null, now, now, now, null, null, null, null, null);
  }

  private static UsernamePasswordAuthenticationToken agentAuth() {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(9L, "system_agent", "System Agent", List.of("system_agent"), List.of()),
        null);
  }
}