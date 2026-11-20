package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.annotation.AnnotationRepository;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.StateMachineService;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewServiceTokenTest {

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

  private AiReviewService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewService(
        repository,
        qualityRepository,
        annotationRepository,
        previewClient,
        stateMachineService,
        new ObjectMapper(),
        new AiReviewProperties(),
        fewShotRetriever);
  }

  @Test
  void returnsTokenTotalsAndAverage() {
    when(repository.getDashboardKpi()).thenReturn(kpi(1_000L, 500L, 1_500L, 10L));

    AiDashboardKpiResponse response = service.getDashboardKpi(ownerAuth());

    assertThat(response.inputTokens()).isEqualTo(1_000L);
    assertThat(response.outputTokens()).isEqualTo(500L);
    assertThat(response.totalTokens()).isEqualTo(1_500L);
    assertThat(response.avgTokensPerJob()).isEqualTo(150D);
  }

  @Test
  void noTokenJobsProduceZeroAverageWithoutNaN() {
    when(repository.getDashboardKpi()).thenReturn(kpi(0L, 0L, 0L, 0L));

    AiDashboardKpiResponse response = service.getDashboardKpi(ownerAuth());

    assertThat(response.avgTokensPerJob()).isZero();
    assertThat(response.totalTokens()).isZero();
  }

  private static AiReviewRepository.DashboardKpiRecord kpi(
      long inputTokens,
      long outputTokens,
      long totalTokens,
      long tokenJobCount) {
    return new AiReviewRepository.DashboardKpiRecord(
        10,
        8,
        1,
        1,
        0,
        2,
        5,
        12D,
        inputTokens,
        outputTokens,
        totalTokens,
        tokenJobCount);
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(1L, "owner", "owner", List.of("owner"), List.of()), null);
  }
}
