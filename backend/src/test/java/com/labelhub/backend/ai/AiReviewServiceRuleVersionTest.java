package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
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

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewServiceRuleVersionTest {

  private static final long RULE_ID = 7L;
  private static final long OWNER_ID = 1L;
  private static final long TASK_ID = 9L;
  private static final String DIMENSIONS =
      "[{\"key\":\"accuracy\",\"label\":\"准确性\",\"weight\":1.0,\"maxScore\":100.0}]";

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
  void createRuleDefaultsToDisabled() {
    when(repository.createRule(
        eq("规则"), isNull(), eq("请审核 {{answer}}"), anyString(),
        eq(80.0), eq(70.0), eq(2), eq(30), eq("disabled"), eq(OWNER_ID)))
        .thenReturn(RULE_ID);
    when(repository.findRule(RULE_ID)).thenReturn(Optional.of(rule(1, "disabled", null)));

    service.createRule(ownerAuth(), request(null));

    verify(repository).insertRuleVersion(
        eq(RULE_ID), eq(1), eq("规则"), isNull(), eq("请审核 {{answer}}"),
        anyString(), eq(80.0), eq(70.0), eq(2), eq(30), eq("disabled"),
        eq(OWNER_ID), eq("created"));
  }

  @Test
  void createRuleRejectsEnabledBeforePublish() {
    assertThatThrownBy(() -> service.createRule(ownerAuth(), request("enabled")))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RULE_NOT_PUBLISHED");
        });
    verify(repository, never()).createRule(
        anyString(), any(), anyString(), anyString(), anyDouble(), anyDouble(),
        anyInt(), anyInt(), anyString(), anyLong());
  }

  @Test
  void updatePublishedRuleKeepsEnabled() {
    when(repository.lockRule(RULE_ID)).thenReturn(Optional.of(rule(1, "enabled", 1)));
    when(repository.updateRule(
        eq(RULE_ID), anyString(), isNull(), anyString(), anyString(),
        eq(80.0), eq(70.0), eq(2), eq(30), eq("enabled"))).thenReturn(1);
    when(repository.findRule(RULE_ID)).thenReturn(Optional.of(rule(2, "enabled", 1)));

    service.updateRule(ownerAuth(), RULE_ID, request("enabled"));

    verify(repository).insertRuleVersion(
        eq(RULE_ID), eq(2), eq("规则"), isNull(), eq("请审核 {{answer}}"),
        anyString(), eq(80.0), eq(70.0), eq(2), eq(30), eq("enabled"),
        eq(OWNER_ID), eq("updated"));
  }

  @Test
  void updateUnpublishedRuleRejectsEnabled() {
    when(repository.lockRule(RULE_ID)).thenReturn(Optional.of(rule(1, "disabled", null)));

    assertThatThrownBy(() -> service.updateRule(ownerAuth(), RULE_ID, request("enabled")))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RULE_NOT_PUBLISHED");
        });
    verify(repository, never()).updateRule(
        eq(RULE_ID), anyString(), any(), anyString(), anyString(), anyDouble(), anyDouble(),
        anyInt(), anyInt(), anyString());
  }

  @Test
  void updateUnpublishedDraftKeepsDisabledByDefault() {
    when(repository.lockRule(RULE_ID)).thenReturn(Optional.of(rule(1, "disabled", null)));
    when(repository.updateRule(
        eq(RULE_ID), anyString(), isNull(), anyString(), anyString(),
        eq(80.0), eq(70.0), eq(2), eq(30), eq("disabled"))).thenReturn(1);
    when(repository.findRule(RULE_ID)).thenReturn(Optional.of(rule(2, "disabled", null)));

    service.updateRule(ownerAuth(), RULE_ID, request(null));

    verify(repository).insertRuleVersion(
        eq(RULE_ID), eq(2), eq("规则"), isNull(), eq("请审核 {{answer}}"),
        anyString(), eq(80.0), eq(70.0), eq(2), eq(30), eq("disabled"),
        eq(OWNER_ID), eq("updated"));
  }

  @Test
  void toggleUnpublishedRejectsEnable() {
    when(repository.lockRule(RULE_ID)).thenReturn(Optional.of(rule(1, "disabled", null)));

    assertThatThrownBy(() -> service.toggleRule(ownerAuth(), RULE_ID, new ToggleAiReviewRuleRequest("enabled")))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RULE_NOT_PUBLISHED");
        });
    verify(repository, never()).toggleRule(eq(RULE_ID), eq("enabled"));
  }

  @Test
  void togglePublishedRestoresEnabled() {
    when(repository.lockRule(RULE_ID)).thenReturn(Optional.of(rule(2, "disabled", 2)));
    when(repository.toggleRule(RULE_ID, "enabled")).thenReturn(1);
    when(repository.findRule(RULE_ID)).thenReturn(Optional.of(rule(3, "enabled", 2)));

    service.toggleRule(ownerAuth(), RULE_ID, new ToggleAiReviewRuleRequest("enabled"));

    verify(repository).insertRuleVersion(
        eq(RULE_ID), eq(3), eq("规则"), isNull(), eq("请审核 {{answer}}"),
        anyString(), eq(80.0), eq(70.0), eq(2), eq(30), eq("enabled"),
        eq(OWNER_ID), eq("status changed to enabled"));
  }

  @Test
  void toggleDisableAlwaysAllowed() {
    when(repository.lockRule(RULE_ID)).thenReturn(Optional.of(rule(1, "enabled", null)));
    when(repository.toggleRule(RULE_ID, "disabled")).thenReturn(1);
    when(repository.findRule(RULE_ID)).thenReturn(Optional.of(rule(2, "disabled", null)));

    service.toggleRule(ownerAuth(), RULE_ID, new ToggleAiReviewRuleRequest("disabled"));

    verify(repository).insertRuleVersion(
        eq(RULE_ID), eq(2), eq("规则"), isNull(), eq("请审核 {{answer}}"),
        anyString(), eq(80.0), eq(70.0), eq(2), eq(30), eq("disabled"),
        eq(OWNER_ID), eq("status changed to disabled"));
  }

  @Test
  void rollbackCopiesTargetAsCandidateAndKeepsCurrentStatusAndPointer() {
    when(repository.lockRule(RULE_ID)).thenReturn(Optional.of(rule(3, "disabled", 3)));
    when(repository.findRuleVersion(RULE_ID, 1)).thenReturn(Optional.of(version(1)));
    when(repository.updateRule(
        eq(RULE_ID), eq("规则"), isNull(), eq("请审核 {{answer}}"), anyString(),
        eq(80.0), eq(70.0), eq(2), eq(30), eq("disabled"))).thenReturn(1);
    when(repository.findRule(RULE_ID)).thenReturn(Optional.of(rule(4, "disabled", 3)));

    service.rollbackRule(
        ownerAuth(),
        RULE_ID,
        new AiReviewRuleRollbackRequest(1, "恢复旧提示词"));

    verify(repository).updateRule(
        eq(RULE_ID), eq("规则"), isNull(), eq("请审核 {{answer}}"), anyString(),
        eq(80.0), eq(70.0), eq(2), eq(30), eq("disabled"));
    verify(repository).insertRuleVersion(
        eq(RULE_ID), eq(4), eq("规则"), isNull(), eq("请审核 {{answer}}"),
        anyString(), eq(80.0), eq(70.0), eq(2), eq(30), eq("disabled"),
        eq(OWNER_ID), eq("copy v1 as candidate: 恢复旧提示词"));
  }

  @Test
  void resolveEnabledRuleRejectsScopeMismatch() {
    when(repository.findEnabledRule(RULE_ID))
        .thenReturn(Optional.of(scopedRule(1, "enabled", 1, TASK_ID)));

    assertThatThrownBy(() -> service.resolveEnabledRule(RULE_ID, TASK_ID + 1))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_RULE_NOT_AVAILABLE");
        });
  }

  @Test
  void listVersionsMapsSummary() {
    when(repository.listRuleVersions(RULE_ID)).thenReturn(List.of(version(2)));

    List<AiReviewRuleVersionSummaryResponse> versions = service.listRuleVersions(ownerAuth(), RULE_ID);

    assertThat(versions).hasSize(1);
    assertThat(versions.get(0).version()).isEqualTo(2);
    assertThat(versions.get(0).changeReason()).isEqualTo("updated");
  }

  @Test
  void nonOwnerCannotReadVersionsOrRollback() {
    assertThatThrownBy(() -> service.listRuleVersions(labelerAuth(), RULE_ID))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    assertThatThrownBy(() -> service.rollbackRule(
        labelerAuth(), RULE_ID, new AiReviewRuleRollbackRequest(1, null)))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    verifyNoInteractions(repository);
  }

  private static AiReviewRuleRequest request(String status) {
    return new AiReviewRuleRequest(
        "规则",
        null,
        "请审核 {{answer}}",
        List.of(new AiReviewDimension("accuracy", "准确性", 1.0, 100)),
        80,
        70,
        2,
        30,
        status);
  }

  private static AiReviewRepository.AiReviewRuleRecord rule(
      int version, String status, Integer publishedVersion) {
    return rule(version, status, publishedVersion, null);
  }

  private static AiReviewRepository.AiReviewRuleRecord scopedRule(
      int version, String status, Integer publishedVersion, Long scopeTaskId) {
    return rule(version, status, publishedVersion, scopeTaskId);
  }

  private static AiReviewRepository.AiReviewRuleRecord rule(
      int version, String status, Integer publishedVersion, Long scopeTaskId) {
    return new AiReviewRepository.AiReviewRuleRecord(
        RULE_ID,
        "规则",
        scopeTaskId,
        scopeTaskId == null ? null : "任务",
        "请审核 {{answer}}",
        DIMENSIONS,
        80,
        70,
        2,
        30,
        status,
        version,
        publishedVersion,
        "owner",
        LocalDateTime.of(2026, 11, 13, 10, 0),
        LocalDateTime.of(2026, 11, 13, 10, 0));
  }

  private static AiReviewRepository.AiReviewRuleVersionRecord version(int version) {
    return new AiReviewRepository.AiReviewRuleVersionRecord(
        RULE_ID,
        version,
        "规则",
        null,
        "请审核 {{answer}}",
        DIMENSIONS,
        80D,
        70D,
        2,
        30,
        "enabled",
        "owner",
        version == 2 ? "updated" : "created",
        LocalDateTime.of(2026, 11, 13, 10, 0));
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    return auth(OWNER_ID, "owner");
  }

  private static UsernamePasswordAuthenticationToken labelerAuth() {
    return auth(2L, "labeler");
  }

  private static UsernamePasswordAuthenticationToken auth(long id, String role) {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(id, role, role, List.of(role), List.of()), null);
  }
}
