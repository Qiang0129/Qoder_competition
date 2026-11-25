package com.labelhub.backend.dataset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;

class DatasetServiceTest {

  private DatasetRepository repository;
  private DatasetFileParser parser;
  private DatasetService service;

  @BeforeEach
  void setUp() {
    repository = mock(DatasetRepository.class);
    parser = mock(DatasetFileParser.class);
    service = new DatasetService(repository, parser, new ObjectMapper());
  }

  @Test
  void datasetWithoutLiveBindingIsVisibleAndHasNoCurrentTask() {
    when(repository.listOwnerDatasets(7)).thenReturn(List.of(dataset(null, null)));
    when(repository.countMediaDistribution(2)).thenReturn(Map.of("text", 30));

    var response = service.listDatasets(owner()).items().getFirst();

    assertThat(response.id()).isEqualTo("2");
    assertThat(response.taskId()).isEmpty();
    assertThat(response.taskTitle()).isNull();
    assertThat(response.description()).contains("未关联任务").doesNotContain("ai_2");
    assertThat(response.itemCount()).isEqualTo(30);
  }

  @Test
  void datasetWithLiveBindingKeepsTaskName() {
    when(repository.listOwnerDatasets(7)).thenReturn(List.of(dataset(3L, "ai_2")));

    var response = service.listDatasets(owner()).items().getFirst();

    assertThat(response.taskId()).isEqualTo("3");
    assertThat(response.taskTitle()).isEqualTo("ai_2");
    assertThat(response.description()).contains("关联任务:ai_2");
  }

  @Test
  void liveCurrentBindingBlocksDatasetDeletion() {
    ownedDataset(3L, "ai_2");

    assertProtected("未删除的任务");
  }

  @Test
  void anotherLiveTaskStillBlocksDeletionWhenCurrentBindingWasDeleted() {
    ownedDataset(null, null);
    when(repository.countActiveTaskReferences(2)).thenReturn(1);

    assertProtected("未删除的任务");
  }

  @Test
  void historicalAssignmentsStillBlockPhysicalDeletion() {
    ownedDataset(null, null);
    when(repository.countAssignments(2)).thenReturn(90);

    assertProtected("保留历史数据");
  }

  @Test
  void historicalAnnotationsStillBlockPhysicalDeletion() {
    ownedDataset(null, null);
    when(repository.countAnnotations(2)).thenReturn(13);

    assertProtected("保留历史数据");
  }

  @Test
  void unusedDatasetWithNoHistoryCanBeDeleted() {
    ownedDataset(null, null);
    when(repository.deleteDataset(7, 2)).thenReturn(1);

    assertThatCode(() -> service.deleteDataset(owner(), 2)).doesNotThrowAnyException();

    verify(repository).deleteDataset(7, 2);
  }

  @Test
  void anotherOwnerCannotDeleteDatasetOrInspectItsReferences() {
    when(repository.findOwnerDataset(7, 2)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.deleteDataset(owner(), 2))
        .isInstanceOfSatisfying(ApiException.class, error ->
            assertThat(error.getStatus()).isEqualTo(HttpStatus.NOT_FOUND));
    verify(repository, never()).countActiveTaskReferences(anyLong());
    verify(repository, never()).deleteDataset(anyLong(), anyLong());
  }

  @Test
  void deletedOrOtherOwnersTaskCannotBeBoundOnCreate() {
    when(repository.taskBelongsToOwner(3, 7)).thenReturn(false);

    assertThatThrownBy(() -> service.createDataset(owner(), new CreateDatasetRequest("3", "qa", "qa_quality")))
        .isInstanceOfSatisfying(ApiException.class, error -> {
          assertThat(error.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
          assertThat(error.getCode()).isEqualTo("TASK_NOT_FOUND");
        });
    verify(repository, never()).createFile(anyLong(), any(), any(), any(), any(), any());
  }

  @Test
  void appendingToDatasetWithDeletedBindingDoesNotAttachNewItemsToDeletedTask() {
    ownedDataset(null, null);
    var file = new MockMultipartFile("file", "data.json", "application/json", "[]".getBytes());
    when(parser.parse(any(), any())).thenReturn(List.of(new ObjectMapper().createObjectNode().put("id", "new")));

    service.importItemsToDataset(owner(), 2, file);

    verify(repository).insertItems(isNull(), org.mockito.ArgumentMatchers.eq(2L), any());
  }

  private void assertProtected(String message) {
    assertThatThrownBy(() -> service.deleteDataset(owner(), 2))
        .isInstanceOfSatisfying(ApiException.class, error -> {
          assertThat(error.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(error.getCode()).isEqualTo("DATASET_IN_USE");
          assertThat(error.getMessage()).contains(message);
        });
    verify(repository, never()).deleteDataset(anyLong(), anyLong());
  }

  private void ownedDataset(Long taskId, String taskTitle) {
    when(repository.findOwnerDataset(7, 2)).thenReturn(Optional.of(dataset(taskId, taskTitle)));
  }

  private DatasetRecord dataset(Long taskId, String taskTitle) {
    return new DatasetRecord(2, taskId, taskTitle, 1L, "qa_quality", 12492L,
        "qa_quality", "imported", 30, 30, 0, null,
        LocalDateTime.of(2026, 11, 9, 10, 55), null);
  }

  private Authentication owner() {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(7, "owner", "Owner", List.of("owner"), List.of()), null);
  }
}
