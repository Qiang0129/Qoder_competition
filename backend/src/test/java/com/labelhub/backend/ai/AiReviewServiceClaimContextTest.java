package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.annotation.AnnotationRepository;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

/** 第6项领取链路：首次冻结、重试复用、旧 Agent 领取未冻结任务。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewServiceClaimContextTest {

  private static final long JOB_ID = 11L;
  private static final long ANNOTATION_ID = 22L;
  private static final long TASK_ID = 33L;
  private static final long ITEM_ID = 55L;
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

  private final ObjectMapper objectMapper = new ObjectMapper();
  private AiReviewService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewService(
        repository,
        qualityRepository,
        annotationRepository,
        previewClient,
        stateMachineService,
        objectMapper,
        new AiReviewProperties(),
        fewShotRetriever);
  }

  @Test
  void firstContextClaimRetrievesAndFreezesContextExcludingCurrentItem() {
    ObjectNode context = context();
    when(repository.findNextPendingJobWithContext()).thenReturn(Optional.of(job(null)));
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(job(null)));
    when(repository.findJobPayload(JOB_ID)).thenReturn(Optional.of(payload(null)));
    when(fewShotRetriever.retrieve(eq(TASK_ID), any(), any(), any(), any())).thenReturn(context);

    AiReviewJobClaimResponse response = service.claimNext(
        agentAuth(), new AiReviewJobClaimRequest(null, true));

    assertThat(response.contextSnapshot()).isEqualTo(context);
    verify(repository).findNextPendingJobWithContext();
    verify(repository, never()).findNextPendingJob();
    verify(repository).freezeJobContextSnapshot(JOB_ID, context.toString());
    verify(fewShotRetriever).retrieve(eq(TASK_ID), eq(java.util.Set.of(ITEM_ID)), any(), any(), any());
  }

  @Test
  void retryClaimReusesFrozenContextWithoutRetrieving() {
    ObjectNode context = context();
    String frozen = context.toString();
    when(repository.findNextPendingJobWithContext()).thenReturn(Optional.of(job(frozen)));
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(job(frozen)));
    when(repository.findJobPayload(JOB_ID)).thenReturn(Optional.of(payload(frozen)));

    AiReviewJobClaimResponse response = service.claimNext(
        agentAuth(), new AiReviewJobClaimRequest(null, true));

    assertThat(response.contextSnapshot()).isEqualTo(context);
    verify(fewShotRetriever, never()).retrieve(anyLong(), any(), any(), any(), any());
    verify(repository, never()).freezeJobContextSnapshot(anyLong(), anyString());
  }

  @Test
  void legacyAgentClaimsOnlyUnfrozenJobAndGetsNullContext() {
    when(repository.findNextPendingJob()).thenReturn(Optional.of(job(null)));
    when(repository.lockJob(JOB_ID)).thenReturn(Optional.of(job(null)));
    when(repository.findJobPayload(JOB_ID)).thenReturn(Optional.of(payload(null)));

    AiReviewJobClaimResponse response = service.claimNext(
        agentAuth(), new AiReviewJobClaimRequest(false));

    assertThat(response.contextSnapshot()).isNull();
    verify(repository).findNextPendingJob();
    verify(repository, never()).findNextPendingJobWithContext();
    verify(fewShotRetriever, never()).retrieve(anyLong(), any(), any(), any(), any());
    verify(repository, never()).freezeJobContextSnapshot(anyLong(), anyString());
  }

  private static ObjectNode context() {
    ObjectMapper mapper = new ObjectMapper();
    ObjectNode context = mapper.createObjectNode();
    context.put("retrievalVersion", "lexical-few-shot-v1");
    context.putArray("examples");
    return context;
  }

  private static AiReviewRepository.AiReviewJobRecord job(String contextSnapshotJson) {
    LocalDateTime now = LocalDateTime.of(2026, 11, 16, 10, 0);
    return new AiReviewRepository.AiReviewJobRecord(
        JOB_ID, ANNOTATION_ID, 1, TASK_ID, "标注质量校验", 1, 5, 7L, "默认质量预审规则",
        RULE_SNAPSHOT, contextSnapshotJson, "pending", null, 0, 0, null, null,
        now, now, null, now, now, now, null, null, null, null, null);
  }

  private static AiReviewRepository.AiReviewJobPayloadRecord payload(String contextSnapshotJson) {
    return new AiReviewRepository.AiReviewJobPayloadRecord(
        JOB_ID, ANNOTATION_ID, TASK_ID, ITEM_ID, "标注质量校验", "{\"stem\":\"题干\"}",
        "text", null, null, "{\"answer\":\"A\"}", "{\"fields\":[]}", RULE_SNAPSHOT,
        contextSnapshotJson);
  }

  private static UsernamePasswordAuthenticationToken agentAuth() {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(9L, "system_agent", "System Agent", List.of("system_agent"), List.of()),
        null);
  }
}
