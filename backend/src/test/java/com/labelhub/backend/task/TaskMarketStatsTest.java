package com.labelhub.backend.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.ai.AiReviewService;
import com.labelhub.backend.auth.AuthRepository;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.labelhub.backend.dataset.DatasetRepository;
import com.labelhub.backend.schema.SchemaRepository;
import com.labelhub.backend.workflow.StateMachineService;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

class TaskMarketStatsTest {

  private static final long LABELER_ID = 4L;
  private TaskRepository repository;
  private TaskService service;

  @BeforeEach
  void setUp() {
    repository = mock(TaskRepository.class);
    service = new TaskService(
        mock(AuthRepository.class), mock(DatasetRepository.class), repository,
        mock(SchemaRepository.class), mock(AiReviewService.class),
        mock(TaskDeadlineSettlementService.class), mock(StateMachineService.class), new ObjectMapper());
  }

  @ParameterizedTest
  @CsvSource({"first-come,claimed", "first-come,returned", "quota,claimed", "quota,returned", "assigned,claimed", "assigned,returned"})
  void pendingWorkIsCountedEvenWhenNoItemsRemainToClaim(String strategy, String status) {
    task(8L, strategy, "published", LocalDateTime.now().plusHours(7), null);
    when(repository.findAssignmentForLabelerTask(8L, LABELER_ID)).thenReturn(Optional.of(assignment(status)));

    MarketTaskStatsResponse stats = stats();

    assertThat(stats.expiringSoonTasks()).isEqualTo(1);
    // Preserve the existing assigned-task availability behavior.
    assertThat(stats.availableTasks()).isEqualTo("assigned".equals(strategy) ? 1 : 0);
  }

  @Test
  void pendingWorkAtPersonalClaimLimitStillTriggersDeadlineReminder() {
    task(8L, "quota", "published", LocalDateTime.now().plusHours(7), null);
    when(repository.countClaimableItems(8L)).thenReturn(28L);
    when(repository.countTaskAssignments(8L)).thenReturn(2L);
    when(repository.countLabelerTaskAssignments(8L, LABELER_ID)).thenReturn(2L);
    when(repository.findAssignmentForLabelerTask(8L, LABELER_ID)).thenReturn(Optional.of(assignment("returned")));

    MarketTaskStatsResponse stats = stats();

    assertThat(stats.availableTasks()).isZero();
    assertThat(stats.expiringSoonTasks()).isEqualTo(1);
  }

  @Test
  void claimableTaskIsCountedOnceAndRetainsRewardAverage() {
    task(8L, "first-come", "published", LocalDateTime.now().plusHours(47), null);
    when(repository.countClaimableItems(8L)).thenReturn(28L);
    when(repository.countTaskAssignments(8L)).thenReturn(2L);
    when(repository.findAssignmentForLabelerTask(8L, LABELER_ID)).thenReturn(Optional.of(assignment("claimed")));

    MarketTaskStatsResponse stats = stats();

    assertThat(stats.availableTasks()).isEqualTo(1);
    assertThat(stats.expiringSoonTasks()).isEqualTo(1);
    assertThat(stats.avgContributionPerItem()).isEqualTo(3D);
  }

  @ParameterizedTest
  @ValueSource(strings = {"submitted", "accepted", "voided"})
  void finishedOrVoidedWorkDoesNotTriggerReminder(String status) {
    task(8L, "first-come", "published", LocalDateTime.now().plusHours(7), null);
    when(repository.findAssignmentForLabelerTask(8L, LABELER_ID)).thenReturn(Optional.of(assignment(status)));

    assertThat(stats().expiringSoonTasks()).isZero();
  }

  @Test
  void fullTaskWithoutCurrentLabelersWorkIsNotCounted() {
    task(8L, "first-come", "published", LocalDateTime.now().plusHours(7), null);

    assertThat(stats().expiringSoonTasks()).isZero();
  }

  @ParameterizedTest
  @CsvSource({"published,-1,false", "published,49,false", "published,7,true", "paused,7,false", "ended,7,false", "draft,7,false"})
  void expiredDistantDeletedAndClosedTasksAreExcluded(String state, long hours, boolean deleted) {
    task(8L, "first-come", state, LocalDateTime.now().plusHours(hours), deleted ? LocalDateTime.now() : null);
    when(repository.findAssignmentForLabelerTask(8L, LABELER_ID)).thenReturn(Optional.of(assignment("claimed")));

    assertThat(stats().expiringSoonTasks()).isZero();
  }

  @Test
  void taskWithoutDeadlineIsNotCounted() {
    task(8L, "first-come", "published", null, null);
    when(repository.findAssignmentForLabelerTask(8L, LABELER_ID)).thenReturn(Optional.of(assignment("claimed")));

    assertThat(stats().expiringSoonTasks()).isZero();
  }

  private void task(long id, String strategy, String state, LocalDateTime deadline, LocalDateTime deletedAt) {
    String metadata = "{\"strategy\":\"" + strategy + "\",\"rewardPerItem\":3,\"maxClaimPerUser\":2}";
    TaskRecord task = new TaskRecord(id, "test", "", state, 1L, "owner", null,
        30, 30, 0, 30, null, null, deadline, metadata,
        LocalDateTime.now().minusDays(1), LocalDateTime.now().minusDays(1), deletedAt, null, null);
    when(repository.listMarketTaskCandidates()).thenReturn(List.of(task));
  }

  private AssignmentRecord assignment(String status) {
    return new AssignmentRecord(1L, 8L, 1L, LABELER_ID, status, null,
        LocalDateTime.now(), null, LocalDateTime.now(), null, "test", "owner",
        30, 30, false, false, LocalDateTime.now().minusDays(1), null, null, null);
  }

  private MarketTaskStatsResponse stats() {
    AuthenticatedUser user = new AuthenticatedUser(LABELER_ID, "labeler", "Labeler", List.of("labeler"), List.of());
    return service.getMarketTaskStats(new UsernamePasswordAuthenticationToken(user, ""));
  }
}
