package com.labelhub.agent.preview;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.config.AgentProperties;
import com.labelhub.agent.review.AiReviewOrchestrator;
import com.labelhub.agent.runtime.AgentRuntimeException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

class PreviewControllerTest {

  private static final String TOKEN = "preview-token";

  private AiReviewOrchestrator orchestrator;
  private PreviewController controller;

  @BeforeEach
  void setUp() {
    orchestrator = mock(AiReviewOrchestrator.class);
    AgentProperties properties = new AgentProperties();
    properties.getPreview().setInternalToken(TOKEN);
    controller = new PreviewController(orchestrator, properties);
  }

  @Test
  void rejectsMissingOrWrongToken() {
    assertThatThrownBy(() -> controller.preview("wrong", request("preview")))
        .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
            assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED));
    verifyNoInteractions(orchestrator);
  }

  @Test
  void rejectsInvalidModeBeforeCallingOrchestrator() {
    assertThatThrownBy(() -> controller.preview(TOKEN, request("compare")))
        .isInstanceOfSatisfying(ResponseStatusException.class, exception ->
            assertThat(exception.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    verifyNoInteractions(orchestrator);
  }

  @Test
  void delegatesPreviewToOrchestrator() {
    AiReviewPreviewRequest request = request("preview");
    AiReviewPreviewResponse response = new AiReviewPreviewResponse(
        "system", "user", 10, 3, null, null, null, 0, null);
    when(orchestrator.preview(request)).thenReturn(response);

    AiReviewPreviewResponse actual = controller.preview(TOKEN, request);

    assertThat(actual).isSameAs(response);
    verify(orchestrator).preview(request);
  }

  @Test
  void mapsInputTooLargeToBadRequest() {
    ResponseEntity<java.util.Map<String, String>> response = controller.handleAgentRuntimeException(
        new AgentRuntimeException(AgentRuntimeException.INPUT_TOO_LARGE, "too large"));

    assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    assertThat(response.getBody()).containsEntry("code", AgentRuntimeException.INPUT_TOO_LARGE);
  }

  private static AiReviewPreviewRequest request(String mode) {
    ObjectMapper mapper = new ObjectMapper();
    return new AiReviewPreviewRequest(
        mode,
        "task",
        mapper.createObjectNode(),
        mapper.createObjectNode(),
        mapper.createObjectNode(),
        mapper.createObjectNode());
  }
}
