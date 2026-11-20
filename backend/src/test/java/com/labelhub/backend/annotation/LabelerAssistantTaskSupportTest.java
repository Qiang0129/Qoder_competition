package com.labelhub.backend.annotation;

import com.fasterxml.jackson.databind.*;
import com.labelhub.backend.auth.*;
import com.labelhub.backend.task.*;
import com.labelhub.backend.workflow.AuditLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import java.time.LocalDateTime;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class LabelerAssistantTaskSupportTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final AnnotationRepository assignments = mock(AnnotationRepository.class);
  private final LabelerAssistantConversationService conversations = mock(LabelerAssistantConversationService.class);
  private final LabelerAssistantSnapshotService service = new LabelerAssistantSnapshotService(assignments,
      mock(AuditLogRepository.class), mock(TaskDeadlineSettlementService.class), conversations, mapper, mock(AnnotationService.class));
  private Authentication auth() {
    return new UsernamePasswordAuthenticationToken(new AuthenticatedUser(7, "labeler", "labeler", List.of("labeler"), List.of()), null);
  }
  private AnnotationRepository.AssignmentItemRecord assignment(String status) {
    var assignment = mock(AnnotationRepository.AssignmentItemRecord.class);
    when(assignment.assignmentId()).thenReturn(1L); when(assignment.taskId()).thenReturn(2L);
    when(assignment.assignmentStatus()).thenReturn(status); when(assignment.taskStatus()).thenReturn("published");
    when(assignment.resubmitDeadline()).thenReturn(LocalDateTime.now().plusDays(1));
    when(assignment.rewardRuleJson()).thenReturn("{\"llmAssistEnabled\":true}");
    when(assignments.findAssignmentForLabeler(1L, 7L)).thenReturn(Optional.of(assignment));
    when(conversations.resolveSessionKey(7L, "owned")).thenReturn("owned");
    return assignment;
  }
  @Test void autoUsesActualNestedFieldsAndOwnerCanChooseBasicOrReview() throws Exception {
    JsonNode fourFields = mapper.readTree("[{\"kind\":\"multi-tab\",\"fieldName\":\"layout\",\"componentProps\":{\"tabs\":[{\"children\":[{\"fieldName\":\"a\"},{\"fieldName\":\"b\"},{\"fieldName\":\"c\"},{\"fieldName\":\"d\"}]}]}}]");
    assertThat(AssistantTaskCapabilities.resolve(mapper.createObjectNode(), fourFields)).isEqualTo("review");
    assertThat(AssistantTaskCapabilities.resolve(mapper.createObjectNode().put("assistantMode", "basic"), fourFields)).isEqualTo("basic");
    var simple = mapper.readTree("[{\"fieldName\":\"rating\",\"kind\":\"single-choice\"}]");
    assertThat(AssistantTaskCapabilities.resolve(mapper.createObjectNode(), simple)).isEqualTo("basic");
    assertThat(AssistantTaskCapabilities.resolve(mapper.createObjectNode().put("assistantMode", "review"), simple)).isEqualTo("review");
    assertThat(AssistantTaskCapabilities.resolve(mapper.createObjectNode(), mapper.readTree("[{\"fieldName\":\"json\",\"kind\":\"json-editor\"}]"))).isEqualTo("review");
    assertThat(AssistantTaskCapabilities.permissions("basic")).containsExactly("read", "interact", "propose");
    assertThat(AssistantTaskCapabilities.permissions("review")).contains("review", "history", "skill");
    assertThat(mapper.readValue("{}", TaskMetadata.class).resolvedAssistantMode()).isEqualTo("auto");
  }
  @Test void rejectsUnknownOwnerModeAtRequestValidation() throws Exception {
    try (var factory = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
      var request = mapper.readValue("{\"title\":\"task\",\"assistantMode\":\"admin\"}", CreateTaskRequest.class);
      assertThat(factory.getValidator().validate(request)).anyMatch(v -> v.getPropertyPath().toString().equals("assistantMode"));
    }
  }
  @Test void returnedSnapshotUsesTrustedFeedbackBoundToRepositoryCurrentRevision() {
    assignment("returned");
    when(assignments.findCurrentAssistantRework(1L)).thenReturn(Optional.of(
        new AnnotationRepository.AssistantReworkRecord(99, 2, "{\"rating\":\"good\"}", "评分忽略了第二个子问")));
    var result = service.prepare(auth(), 1, new AssistantAskRequest("帮我修改", List.of(), "owned"));
    assertThat(result.rework().path("reason").asText()).isEqualTo("评分忽略了第二个子问");
    assertThat(result.rework().path("revision").asInt()).isEqualTo(2);
    assertThat(result.rework().path("previousAnswer").path("rating").asText()).isEqualTo("good");
    assertThat(result.rework().path("resubmitDeadline").asText()).isNotBlank();
  }
  @Test void nonReturnedAssignmentDoesNotExposeOldRejectionAndMissingFeedbackIsExplicit() {
    assignment("claimed");
    assertThat(service.prepare(auth(), 1, new AssistantAskRequest("检查", List.of(), "owned")).rework()).isEmpty();
    verify(assignments, never()).findCurrentAssistantRework(anyLong());
    assignment("returned");
    var rework = service.prepare(auth(), 1, new AssistantAskRequest("检查", List.of(), "owned")).rework();
    assertThat(rework.path("returned").asBoolean()).isTrue();
    assertThat(rework.has("reason")).isFalse();
  }
  @Test void anotherLabelerCannotReadFeedback() {
    when(assignments.findAssignmentForLabeler(1L, 7L)).thenReturn(Optional.empty());
    assertThatThrownBy(() -> service.prepare(auth(), 1, new AssistantAskRequest("检查", List.of(), "owned")))
        .isInstanceOf(ApiException.class);
    verify(assignments, never()).findCurrentAssistantRework(anyLong());
  }
}
