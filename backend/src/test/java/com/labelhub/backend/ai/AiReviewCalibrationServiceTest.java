package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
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
class AiReviewCalibrationServiceTest {

  private static final long RULE_ID = 7L;
  private static final long TASK_ID = 2041L;
  private static final int VERSION = 3;
  private static final String DIMENSIONS =
      "[{\"key\":\"accuracy\",\"label\":\"准确性\",\"weight\":0.5,\"maxScore\":100.0},"
          + "{\"key\":\"completeness\",\"label\":\"完整性\",\"weight\":0.5,\"maxScore\":100.0}]";

  @Mock
  private AiReviewRepository repository;

  @Mock
  private AiReviewCalibrationRepository calibrationRepository;

  private AiReviewCalibrationService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewCalibrationService(repository, calibrationRepository, new ObjectMapper());
  }

  @Test
  void recommendsWhenBothClassesPresent() {
    stubTask();
    stubVersion(null);
    when(calibrationRepository.findGoldSamples(TASK_ID, RULE_ID, VERSION)).thenReturn(List.of(
        gold(1L, "approve", aiResult(90, 90, null, null, null)),
        gold(2L, "return", aiResult(50, 50, null, null, confirmedVerification()))));

    AiReviewCalibrationResponse response = service.calibrate(ownerAuth(), RULE_ID, request());

    assertThat(response.manifest().eligibleCount()).isEqualTo(2);
    assertThat(response.manifest().excludedCount()).isZero();
    assertThat(response.manifest().approveCount()).isEqualTo(1);
    assertThat(response.manifest().rejectCount()).isEqualTo(1);
    assertThat(response.baseline()).isNotNull();
    assertThat(response.baseline().metrics().falseRejectRate()).isEqualTo(0.0);
    assertThat(response.baseline().metrics().falsePassRate()).isEqualTo(0.0);
    assertThat(response.baseline().metrics().coverage()).isEqualTo(1.0);
    assertThat(response.recommendation()).isNotNull();
    assertThat(response.candidates()).isNotEmpty().hasSizeLessThanOrEqualTo(10);
    assertThat(response.candidateCount()).isPositive();

    for (AiReviewCalibrationCandidate candidate : response.candidates()) {
      assertThat(candidate.weights()).containsKeys("accuracy", "completeness");
      assertThat(candidate.weights().values().stream().mapToDouble(Double::doubleValue).sum())
          .isCloseTo(1.0, within(1e-9));
      assertThat(candidate.passThreshold()).isGreaterThanOrEqualTo(candidate.needHumanThreshold());
    }
  }

  @Test
  void missingVerificationDowngradesToHumanAndCannotInflateCoverage() {
    stubTask();
    stubVersion(null);
    when(calibrationRepository.findGoldSamples(TASK_ID, RULE_ID, VERSION)).thenReturn(List.of(
        gold(1L, "approve", aiResult(90, 90, null, null, null)),
        gold(2L, "return", aiResult(50, 50, null, null, null))));

    AiReviewCalibrationResponse response = service.calibrate(ownerAuth(), RULE_ID, request());

    // REJECT 触发核验，但无已确认证据只能转人工；转人工不计入 coverage。
    assertThat(response.baseline().metrics().coverage()).isEqualTo(0.5);
    assertThat(response.baseline().metrics().falsePassRate()).isEqualTo(0.0);
    assertThat(response.recommendation()).isNotNull();
    assertThat(response.recommendation().metrics().coverage()).isEqualTo(0.5);
    assertThat(response.recommendation().metrics().falsePassRate()).isEqualTo(0.0);
  }

  @Test
  void filtersCandidatesByFalseRejectAndCoverage() {
    stubTask();
    stubVersion(null);
    when(calibrationRepository.findGoldSamples(TASK_ID, RULE_ID, VERSION)).thenReturn(List.of(
        gold(1L, "approve", aiResult(90, 90, null, null, null)),
        gold(2L, "approve", aiResult(60, 60, null, null, confirmedVerification())),
        gold(3L, "return", aiResult(60, 60, null, null, confirmedVerification())),
        gold(4L, "return", aiResult(90, 90, null, null, null))));

    AiReviewCalibrationResponse response =
        service.calibrate(ownerAuth(), RULE_ID, request(0.25, 0.6, 5));

    assertThat(response.recommendation()).isNotNull();
    assertThat(response.recommendation().metrics().falseRejectRate()).isLessThanOrEqualTo(0.25);
    for (AiReviewCalibrationCandidate candidate : response.candidates()) {
      assertThat(candidate.metrics().falseRejectRate()).isNotNull();
      assertThat(candidate.metrics().falseRejectRate()).isLessThanOrEqualTo(0.25);
      assertThat(candidate.metrics().coverage()).isNotNull();
      assertThat(candidate.metrics().coverage()).isGreaterThanOrEqualTo(0.6);
    }
  }

  @Test
  void deterministicAndBoundedCandidateSearch() {
    stubTask();
    stubVersion(null);
    when(calibrationRepository.findGoldSamples(TASK_ID, RULE_ID, VERSION)).thenReturn(List.of(
        gold(1L, "approve", aiResult(90, 90, null, null, null)),
        gold(2L, "return", aiResult(50, 50, null, null, confirmedVerification()))));

    AiReviewCalibrationResponse first = service.calibrate(ownerAuth(), RULE_ID, request(null, null, 1));
    AiReviewCalibrationResponse second = service.calibrate(ownerAuth(), RULE_ID, request(null, null, 1));

    assertThat(first.manifest().sampleIds()).isEqualTo(second.manifest().sampleIds());
    assertThat(first.manifest().sampleHash()).isEqualTo(second.manifest().sampleHash());
    assertThat(first.candidates()).isEqualTo(second.candidates());
    assertThat(first.recommendation()).isEqualTo(second.recommendation());
    assertThat(first.candidateCount()).isEqualTo(second.candidateCount());
    assertThat(first.searchTruncated()).isEqualTo(second.searchTruncated());
    assertThat(first.candidates()).hasSizeLessThanOrEqualTo(10);
    assertThat(first.candidateCount()).isEqualTo(10000);
    assertThat(first.searchTruncated()).isTrue();
  }

  @Test
  void nonOwnerIsForbidden() {
    assertThatThrownBy(() -> service.calibrate(labelerAuth(), RULE_ID, request()))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
    verifyNoInteractions(repository, calibrationRepository);
  }

  @Test
  void completedTaskCalibratesNormally() {
    stubTask("completed");
    stubVersion(null);
    when(calibrationRepository.findGoldSamples(TASK_ID, RULE_ID, VERSION)).thenReturn(List.of(
        gold(1L, "approve", aiResult(90, 90, null, null, null)),
        gold(2L, "return", aiResult(50, 50, null, null, confirmedVerification()))));

    AiReviewCalibrationResponse response = service.calibrate(ownerAuth(), RULE_ID, request());

    assertThat(response.manifest().eligibleCount()).isEqualTo(2);
    assertThat(response.recommendation()).isNotNull();
  }

  @Test
  void scopeMismatchIsRejected() {
    stubTask();
    stubVersion(9999L);

    assertThatThrownBy(() -> service.calibrate(ownerAuth(), RULE_ID, request()))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_CALIBRATION_SCOPE_MISMATCH"));
  }

  @Test
  void invalidTaskIdAndVersionAreRejected() {
    assertThatThrownBy(() -> service.calibrate(
        ownerAuth(), RULE_ID, new AiReviewCalibrationRequest("abc", VERSION, null, null, null)))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_CALIBRATION_TASK_ID"));
    assertThatThrownBy(() -> service.calibrate(
        ownerAuth(), RULE_ID, new AiReviewCalibrationRequest(Long.toString(TASK_ID), 0, null, null, null)))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_CALIBRATION_VERSION"));
    verifyNoInteractions(repository, calibrationRepository);
  }

  @Test
  void invalidConstraintsAreRejected() {
    assertThatThrownBy(() -> service.calibrate(ownerAuth(), RULE_ID, request(1.5, 0.5, 5)))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_CALIBRATION_CONSTRAINT"));
    assertThatThrownBy(() -> service.calibrate(ownerAuth(), RULE_ID, request(0.05, 0.0, 5)))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_CALIBRATION_CONSTRAINT"));
    assertThatThrownBy(() -> service.calibrate(ownerAuth(), RULE_ID, request(0.05, 0.5, 11)))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_CALIBRATION_CONSTRAINT"));
    verifyNoInteractions(repository, calibrationRepository);
  }

  private void stubTask() {
    stubTask("active");
  }

  private void stubTask(String status) {
    when(repository.findBatchTaskContext(TASK_ID)).thenReturn(Optional.of(
        new AiReviewRepository.BatchTaskContextRecord(TASK_ID, status, RULE_ID)));
  }

  private void stubVersion(Long scopeTaskId) {
    when(repository.findRuleVersion(RULE_ID, VERSION)).thenReturn(Optional.of(version(scopeTaskId)));
  }

  private static AiReviewRepository.AiReviewRuleVersionRecord version(Long scopeTaskId) {
    return new AiReviewRepository.AiReviewRuleVersionRecord(
        RULE_ID,
        VERSION,
        "规则",
        scopeTaskId,
        "请审核 {{answer}}",
        DIMENSIONS,
        80D,
        70D,
        2,
        30,
        "enabled",
        "owner",
        "created",
        LocalDateTime.of(2026, 11, 20, 10, 0));
  }

  private static AiReviewCalibrationRequest request() {
    return request(null, null, null);
  }

  private static AiReviewCalibrationRequest request(
      Double maxFalseRejectRate, Double minCoverage, Integer thresholdStep) {
    return new AiReviewCalibrationRequest(
        Long.toString(TASK_ID), VERSION, maxFalseRejectRate, minCoverage, thresholdStep);
  }

  private static AiReviewCalibrationRepository.GoldSampleRecord gold(
      long id, String humanDecision, String aiResultJson) {
    return new AiReviewCalibrationRepository.GoldSampleRecord(
        id, humanDecision, "{\"taskTitle\":\"t\"}", aiResultJson);
  }

  private static String aiResult(
      double accuracy,
      double completeness,
      String riskFlags,
      String fieldIssues,
      String verification) {
    StringBuilder json = new StringBuilder();
    json.append("{\"scores\":{\"accuracy\":").append(accuracy)
        .append(",\"completeness\":").append(completeness).append("},")
        .append("\"riskFlags\":").append(riskFlags == null ? "[]" : riskFlags)
        .append(",\"fieldIssues\":").append(fieldIssues == null ? "[]" : fieldIssues);
    if (verification != null) {
      json.append(",\"verification\":").append(verification);
    }
    json.append('}');
    return json.toString();
  }

  private static String confirmedVerification() {
    return "{\"policyVersion\":\"evidence-verification-v1\",\"required\":true,"
        + "\"status\":\"confirmed\",\"supported\":true,\"confidence\":0.9}";
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    return auth(1L, "owner");
  }

  private static UsernamePasswordAuthenticationToken labelerAuth() {
    return auth(2L, "labeler");
  }

  private static UsernamePasswordAuthenticationToken auth(long id, String role) {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(id, role, role, List.of(role), List.of()), null);
  }
}
