package com.labelhub.backend.annotation;
import com.fasterxml.jackson.databind.*;
import com.labelhub.backend.auth.*;
import com.labelhub.backend.task.TaskDeadlineSettlementService;
import com.labelhub.backend.workflow.AuditLogRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class LabelerAssistantContextRefreshTest {
  @Test void forwardsOnlyAuthoritativeSnapshotWithCurrentBrowserDraftAndInternalToken() throws Exception {
    var snapshots = mock(LabelerAssistantSnapshotService.class); var properties = new AgentAssistantProperties();
    var mapper = new ObjectMapper(); var received = new AtomicReference<JsonNode>();
    var header = new AtomicReference<String>(); var auth = mock(Authentication.class);
    var assignment = mock(AnnotationRepository.AssignmentItemRecord.class);
    when(assignment.rewardRuleJson()).thenReturn("{\"assistantMode\":\"basic\"}");
    when(assignment.assignmentId()).thenReturn(1L); when(assignment.itemId()).thenReturn(3L); when(assignment.taskId()).thenReturn(2L);
    var context = new LabelerAssistantContext(new AuthenticatedUser(7, "labeler", "labeler", List.of("labeler"), List.of()),
        assignment, "refresh", List.of(), "owned", true, mapper.createObjectNode().put("text", "trusted"),
        mapper.createArrayNode(), mapper.createObjectNode().put("label", "saved"), mapper.createObjectNode(),
        mapper.createObjectNode().put("returned", true).put("reason", "trusted feedback"));
    when(snapshots.prepare(eq(auth), eq(1L), any())).thenReturn(context);
    var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/api/labeler-assistant/context", exchange -> {
      header.set(exchange.getRequestHeaders().getFirst("X-LabelHub-Agent-Token"));
      received.set(mapper.readTree(exchange.getRequestBody())); exchange.sendResponseHeaders(204, -1); exchange.close();
    });
    server.start();
    try {
      properties.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort()); properties.setInternalToken("internal-test");
      var service = new LabelerAssistantAgentService(snapshots, mock(LabelerAssistantService.class), properties, mapper);
      service.refreshContext(auth, "owned", new AssistantContextRefreshRequest("request", "owned", 1,
          mapper.createObjectNode().put("label", "unsaved"), "schema"));
      assertThat(header.get()).isEqualTo("internal-test");
      JsonNode snapshot = received.get().path("snapshot");
      assertThat(snapshot.path("labelerId").asText()).isEqualTo("7");
      assertThat(snapshot.path("rawPayload").path("text").asText()).isEqualTo("trusted");
      assertThat(snapshot.path("draftAnswer").path("label").asText()).isEqualTo("unsaved");
      assertThat(snapshot.path("sessionKey").asText()).isEqualTo("owned");
      assertThat(snapshot.path("assistantMode").asText()).isEqualTo("basic");
      assertThat(snapshot.path("permissions").toString()).doesNotContain("review", "history", "skill");
      assertThat(snapshot.path("rework").path("reason").asText()).isEqualTo("trusted feedback");
      verify(snapshots).requireCurrentSchema(context, "schema");
    } finally { server.stop(0); }
  }
  @Test void ownershipFailureNeverReachesAgent() {
    var conversations = mock(LabelerAssistantConversationService.class); var agent = mock(LabelerAssistantAgentService.class);
    var controller = new LabelerAssistantConversationController(conversations, agent,
        mock(LabelerAssistantPatchService.class), mock(LabelerAssistantSkillService.class));
    var auth = mock(Authentication.class);
    when(conversations.requireOwnedSession(auth, "other")).thenThrow(new ApiException(org.springframework.http.HttpStatus.FORBIDDEN, "FORBIDDEN", "not owned"));
    assertThatThrownBy(() -> controller.refreshContext(auth,
        new AssistantContextRefreshRequest("r", "other", 1, new ObjectMapper().createObjectNode(), "s")))
        .isInstanceOf(ApiException.class);
    verifyNoInteractions(agent);
  }
  @Test void schemaChangeRejectsStaleBrowserDraft() throws Exception {
    var assignments = mock(AnnotationRepository.class);
    var annotationService = new AnnotationService(assignments, mock(com.labelhub.backend.task.TaskService.class),
        mock(TaskDeadlineSettlementService.class), mock(com.labelhub.backend.ai.AiReviewService.class),
        mock(AnswerValidationService.class), mock(com.labelhub.backend.workflow.StateMachineService.class), new ObjectMapper());
    var service = new LabelerAssistantSnapshotService(assignments, mock(AuditLogRepository.class),
        mock(TaskDeadlineSettlementService.class), mock(LabelerAssistantConversationService.class), new ObjectMapper(), annotationService);
    var assignment = mock(AnnotationRepository.AssignmentItemRecord.class);
    when(assignment.rewardRuleJson()).thenReturn("{\"schemaVersionId\":5}");
    String json = "{\"fields\":[]}";
    when(assignments.findSchema(5L)).thenReturn(Optional.of(new AnnotationRepository.SchemaSnapshotRecord(5, 1, json, "published", null)));
    var context = mock(LabelerAssistantContext.class); when(context.assignment()).thenReturn(assignment);
    assertThatThrownBy(() -> service.requireCurrentSchema(context, "old-version")).isInstanceOf(ApiException.class);
    String digest = HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest("{\"fields\":[],\"tabs\":[{\"id\":\"annotation\",\"label\":\"标注\"}]}".getBytes(StandardCharsets.UTF_8)));
    assertThatCode(() -> service.requireCurrentSchema(context, digest)).doesNotThrowAnyException();
  }
  @Test void invalidDraftIsRejectedBeforeSnapshotLookup() {
    var snapshots = mock(LabelerAssistantSnapshotService.class);
    var service = new LabelerAssistantAgentService(snapshots, mock(LabelerAssistantService.class), new AgentAssistantProperties(), new ObjectMapper());
    assertThatThrownBy(() -> service.refreshContext(mock(Authentication.class), "s",
        new AssistantContextRefreshRequest("r", "s", 1, new ObjectMapper().createArrayNode(), null))).isInstanceOf(ApiException.class);
    verifyNoInteractions(snapshots);
  }
}
