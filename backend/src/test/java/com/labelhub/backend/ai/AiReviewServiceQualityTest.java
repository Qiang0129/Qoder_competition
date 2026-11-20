package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.annotation.AnnotationRepository;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.workflow.StateMachineService;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

/** 两个质量只读接口的服务层契约：补零、窗口、白名单、权限与分组截断。 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewServiceQualityTest {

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

  /** 20. reviewedSamples 等于矩阵求和；弃权数取自出结论窗口，可与矩阵弃权行不同。 */
  @Test
  void overviewKeepsEvaluationAndDecisionWindowsSeparate() {
    when(qualityRepository.getQualityMatrix(any())).thenReturn(List.of(
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "approve", 4),
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "return", 1),
        new AiReviewQualityRepository.QualityMatrixRecord("REJECT", "return", 2),
        new AiReviewQualityRepository.QualityMatrixRecord("NEED_HUMAN_REVIEW", "approve", 1)));
    // 出结论窗口含未复核样本，因此弃权数(5)大于矩阵里已复核的弃权数(1)。
    when(qualityRepository.getDecisionWindowCounts(any()))
        .thenReturn(new AiReviewQualityRepository.DecisionWindowCountsRecord(12, 5, 6, 5));

    AiQualityOverviewResponse response = service.getQualityOverview(ownerAuth(), 30, null, null);

    assertThat(response.reviewedSamples()).isEqualTo(8);
    assertThat(response.strictAgreeCount()).isEqualTo(6);
    assertThat(response.agreementRate()).isEqualTo(6D / 8D);
    assertThat(response.rejectSamples()).isEqualTo(2);
    assertThat(response.passSamples()).isEqualTo(5);
    assertThat(response.decidedSamples()).isEqualTo(12);
    assertThat(response.decidedNeedHumanCount()).isEqualTo(5);
    assertThat(response.needHumanRate()).isEqualTo(5D / 12D);
    assertThat(response.passTotal()).isEqualTo(6);
    assertThat(response.passReviewed()).isEqualTo(5);
    assertThat(response.passSamplingCoverage()).isEqualTo(5D / 6D);
    assertThat(response.matrix()).hasSize(12);
    assertThat(response.matrix().stream().mapToLong(AiQualityMatrixCellResponse::count).sum())
        .isEqualTo(response.reviewedSamples());
  }

  /** 21. Repository 只返回 2 格时，响应仍固定补零为 12 格且顺序不变。 */
  @Test
  void matrixIsZeroFilledInFixedOrder() {
    when(qualityRepository.getQualityMatrix(any())).thenReturn(List.of(
        new AiReviewQualityRepository.QualityMatrixRecord("REJECT", "escalate", 3),
        new AiReviewQualityRepository.QualityMatrixRecord("PASS", "approve", 2)));
    when(qualityRepository.getDecisionWindowCounts(any()))
        .thenReturn(new AiReviewQualityRepository.DecisionWindowCountsRecord(0, 0, 0, 0));

    List<AiQualityMatrixCellResponse> matrix =
        service.getQualityOverview(ownerAuth(), 30, null, null).matrix();

    assertThat(matrix).hasSize(12);
    List<String> expectedOrder = new ArrayList<>();
    for (String aiDecision : AiQualityMetrics.AI_DECISIONS) {
      for (String humanDecision : AiQualityMetrics.HUMAN_DECISIONS) {
        expectedOrder.add(aiDecision + "|" + humanDecision);
      }
    }
    assertThat(matrix).extracting(cell -> cell.aiDecision() + "|" + cell.humanDecision())
        .containsExactlyElementsOf(expectedOrder);
    assertThat(matrix.get(0).count()).isEqualTo(2);
    assertThat(matrix.get(11).count()).isEqualTo(3);
    assertThat(matrix.stream().filter(cell -> cell.count() == 0)).hasSize(10);
  }

  /** 22. days 缺省为 30，非法值抛 400。 */
  @Test
  void daysDefaultsToThirtyAndRejectsUnsupportedValues() {
    stubEmptyQuality();

    assertThat(service.getQualityOverview(ownerAuth(), null, null, null).windowDays()).isEqualTo(30);
    assertThat(service.getQualityGroups(ownerAuth(), "rule", null, null)).isEmpty();

    assertThatThrownBy(() -> service.getQualityOverview(ownerAuth(), 14, null, null))
        .isInstanceOf(ApiException.class)
        .extracting(error -> ((ApiException) error).getCode())
        .isEqualTo("INVALID_AI_DASHBOARD_DAYS");
    assertThatThrownBy(() -> service.getQualityGroups(ownerAuth(), "task", 14, null))
        .isInstanceOf(ApiException.class)
        .extracting(error -> ((ApiException) error).getCode())
        .isEqualTo("INVALID_AI_DASHBOARD_DAYS");
  }

  /** 22b. 窗口按自然日对齐，左闭右开，且 taskId/ruleId 透传到过滤器。 */
  @Test
  void qualityWindowIsDayAlignedAndPassesDimensionFilters() {
    stubEmptyQuality();

    service.getQualityOverview(ownerAuth(), 7, "12", "34");

    ArgumentCaptor<AiReviewQualityRepository.QualityFilter> captor =
        ArgumentCaptor.forClass(AiReviewQualityRepository.QualityFilter.class);
    verify(qualityRepository).getQualityMatrix(captor.capture());
    AiReviewQualityRepository.QualityFilter filter = captor.getValue();
    assertThat(filter.taskId()).isEqualTo(12L);
    assertThat(filter.ruleId()).isEqualTo(34L);
    assertThat(filter.ownerId()).isNull();
    assertThat(filter.reviewerId()).isNull();
    assertThat(filter.scopePredicate()).isEmpty();
    assertThat(filter.scopePredicateHr2()).isEmpty();
    assertThat(filter.endExclusive()).isEqualTo(filter.startAt().plusDays(7));
    assertThat(filter.endExclusive().toLocalTime()).isEqualTo(java.time.LocalTime.MIDNIGHT);
    assertThat(filter.startAt().toLocalTime()).isEqualTo(java.time.LocalTime.MIDNIGHT);
  }

  /** 23. groupBy 非法值与 null 都抛 400，不静默回落。 */
  @Test
  void invalidGroupByIsRejected() {
    for (String groupBy : new String[] {null, "", "reviewer", "RULES"}) {
      assertThatThrownBy(() -> service.getQualityGroups(ownerAuth(), groupBy, 30, null))
          .isInstanceOf(ApiException.class)
          .extracting(error -> ((ApiException) error).getCode())
          .isEqualTo("INVALID_AI_QUALITY_GROUP_BY");
    }
    verifyNoInteractions(qualityRepository);
  }

  /** 23b. 大小写与空格归一后仍可接受。 */
  @Test
  void groupByIsNormalizedBeforeWhitelistCheck() {
    when(qualityRepository.getQualityGroupMatrix(eq("rule"), any())).thenReturn(List.of());

    service.getQualityGroups(ownerAuth(), " Rule ", 30, null);

    verify(qualityRepository).getQualityGroupMatrix(eq("rule"), any());
  }

  /** 24. 非 AI 管理员调用两个接口都被拒绝，且不触发任何查询。 */
  @Test
  void nonAiManagerCannotReadQuality() {
    UsernamePasswordAuthenticationToken labeler = auth(2L, "labeler");

    assertThatThrownBy(() -> service.getQualityOverview(labeler, 30, null, null))
        .isInstanceOf(ApiException.class)
        .extracting(error -> ((ApiException) error).getStatus())
        .isEqualTo(HttpStatus.FORBIDDEN);
    assertThatThrownBy(() -> service.getQualityGroups(labeler, "rule", 30, null))
        .isInstanceOf(ApiException.class)
        .extracting(error -> ((ApiException) error).getStatus())
        .isEqualTo(HttpStatus.FORBIDDEN);
    verifyNoInteractions(qualityRepository);
  }

  /** 25. 25 个规则组只返回 20 条，按 reviewedSamples 降序；截断发生在聚合之后。 */
  @Test
  void ruleGroupsAreSortedAndTruncatedAfterAggregation() {
    List<AiReviewQualityRepository.GroupQualityMatrixRecord> cells = new ArrayList<>();
    // 故意乱序写入，且每组只给一格，验证 Service 排序而不是依赖 SQL 顺序。
    for (long ruleId = 1; ruleId <= 25; ruleId++) {
      cells.add(new AiReviewQualityRepository.GroupQualityMatrixRecord(
          Long.toString(ruleId), "规则" + ruleId, "1", "PASS", "approve", ruleId));
    }
    java.util.Collections.shuffle(cells, new java.util.Random(42));
    when(qualityRepository.getQualityGroupMatrix(eq("rule"), any())).thenReturn(cells);

    List<AiQualityGroupResponse> groups = service.getQualityGroups(ownerAuth(), "rule", 30, null);

    assertThat(groups).hasSize(20);
    // 样本量降序：count=25 的组排第一，count=1..5 的五个组被截断掉。
    assertThat(groups).extracting(AiQualityGroupResponse::groupKey)
        .containsExactlyElementsOf(
            java.util.stream.LongStream.iterate(25, n -> n - 1).limit(20).mapToObj(Long::toString).toList());
    assertThat(groups).extracting(AiQualityGroupResponse::reviewedSamples)
        .isSortedAccordingTo(java.util.Comparator.reverseOrder());
    assertThat(groups.get(0).strictAgreeCount()).isEqualTo(25);
    assertThat(groups.get(0).agreementRate()).isEqualTo(1D);
  }

  /** 25b. 任务分组上限是 10，且 ruleVersion 为 null。 */
  @Test
  void taskGroupsUseTenItemLimit() {
    List<AiReviewQualityRepository.GroupQualityMatrixRecord> cells = new ArrayList<>();
    for (long taskId = 1; taskId <= 15; taskId++) {
      cells.add(new AiReviewQualityRepository.GroupQualityMatrixRecord(
          Long.toString(taskId), "任务" + taskId, null, "REJECT", "return", taskId));
    }
    when(qualityRepository.getQualityGroupMatrix(eq("task"), any())).thenReturn(cells);

    List<AiQualityGroupResponse> groups = service.getQualityGroups(ownerAuth(), "task", 30, null);

    assertThat(groups).hasSize(10);
    assertThat(groups.get(0).groupKey()).isEqualTo("15");
    assertThat(groups).allSatisfy(group -> assertThat(group.ruleVersion()).isNull());
  }

  /** 25c. 样本量相同时按 groupKey 降序，保证分页结果稳定。 */
  @Test
  void equalSampleGroupsFallBackToKeyDescending() {
    when(qualityRepository.getQualityGroupMatrix(eq("rule"), any())).thenReturn(List.of(
        new AiReviewQualityRepository.GroupQualityMatrixRecord("3", "规则三", "1", "PASS", "approve", 5),
        new AiReviewQualityRepository.GroupQualityMatrixRecord("9", "规则九", "1", "PASS", "approve", 5),
        new AiReviewQualityRepository.GroupQualityMatrixRecord("1", "规则一", "1", "PASS", "approve", 5)));

    assertThat(service.getQualityGroups(ownerAuth(), "rule", 30, null))
        .extracting(AiQualityGroupResponse::groupKey)
        .containsExactly("9", "3", "1");
  }

  private void stubEmptyQuality() {
    when(qualityRepository.getQualityMatrix(any())).thenReturn(List.of());
    when(qualityRepository.getDecisionWindowCounts(any()))
        .thenReturn(new AiReviewQualityRepository.DecisionWindowCountsRecord(0, 0, 0, 0));
    when(qualityRepository.getQualityGroupMatrix(any(), any())).thenReturn(List.of());
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    return auth(1L, "owner");
  }

  private static UsernamePasswordAuthenticationToken auth(long id, String role) {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(id, role, role, List.of(role), List.of()), null);
  }
}
