package com.labelhub.backend.annotation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.*;
import com.labelhub.backend.workflow.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class LabelerAssistantPatchServiceTest {
  private final AnnotationRepository assignments = mock(AnnotationRepository.class);
  private final AuditLogRepository audit = mock(AuditLogRepository.class);
  private final LabelerAssistantConversationService conversations = mock(LabelerAssistantConversationService.class);
  private final LabelerAssistantPatchService service = new LabelerAssistantPatchService(assignments, audit, conversations, new ObjectMapper());
  private Authentication auth(String role) {
    return new UsernamePasswordAuthenticationToken(new AuthenticatedUser(7L, "labeler", "labeler", List.of(role), List.of()), null);
  }
  private AssistantPatchDecisionRequest request(String decision) {
    return new AssistantPatchDecisionRequest(1L, "owned", "proposal", "call", decision, List.of("rating"));
  }
  @Test void auditsUndoAndConflictWithoutWritingDraftValues() {
    var auth = auth("labeler");
    when(conversations.requireOwnedSession(auth, "owned")).thenReturn("owned");
    when(assignments.findAssignmentForLabeler(1L, 7L)).thenReturn(Optional.of(mock(AnnotationRepository.AssignmentItemRecord.class)));
    for (String decision : List.of("undo", "conflict")) {
      service.recordDecision(auth, request(decision));
      verify(audit).insert(eq(WorkflowEntityType.ASSIGNMENT), eq(1L), eq(7L), eq("labeler"),
          eq("labeler_assistant.patch_" + decision), isNull(), isNull(), anyString(), isNull(), isNull(),
          argThat(json -> json.contains("\"proposalId\":\"proposal\"") && json.contains("patch_" + decision)));
    }
  }
  @Test void ownershipAndRoleChecksStillApplyToNewDecisions() {
    var auth = auth("labeler");
    when(conversations.requireOwnedSession(auth, "owned")).thenThrow(new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN", "not owned"));
    assertThatThrownBy(() -> service.recordDecision(auth, request("undo"))).isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> service.recordDecision(auth("reviewer"), request("conflict"))).isInstanceOf(ApiException.class);
    assertThatThrownBy(() -> service.recordDecision(auth, request("overwrite"))).isInstanceOf(ApiException.class);
    verifyNoInteractions(audit);
  }
}
