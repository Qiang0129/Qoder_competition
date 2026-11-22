package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AiReviewOptimizationControllerTest {

  @Mock private AiReviewService rules;
  @Mock private AiReviewRepository repository;
  @Mock private AiReviewFeedbackService feedback;
  @Mock private AiReviewPreviewClient agent;
  private final ObjectMapper mapper = new ObjectMapper();
  private AiReviewOptimizationController controller;

  @BeforeEach
  void setUp() {
    controller = new AiReviewOptimizationController(rules, repository, feedback, agent, mapper);
    when(rules.getRule(null, 7L)).thenReturn(new AiReviewRuleResponse(
        "7", "QA", "9", "Task", "Current draft", List.of(), 80,
        70, 1, 30, "enabled", 4, 3, true, null, null));
    when(repository.findRuleVersion(7L, 3)).thenReturn(Optional.of(
        new AiReviewRepository.AiReviewRuleVersionRecord(
            7L, 3, "QA", 9L, "Published template", "[]", 80D, 70D, 1,
            30, "enabled", null, "created", null)));
  }

  @AfterEach
  void tearDown() {
    controller.shutdown();
  }

  @Test
  void streamsStepsAndSavesOnlyTheExplicitlySelectedOption() throws Exception {
    stubProposals();
    var state = waitForProposal();
    assertThat(state.steps().stream().map(step -> step.path("stage").asText()))
        .containsExactly("queued", "generating", "baseline");
    verify(rules, never()).saveOptimizedPrompt(any(), eq(7L), eq(4), any(), any(), eq(9L), any(), any(), any());

    controller.decide(null, 7L, new AiReviewOptimizationController.Decision(state.proposal().id(), 2));

    verify(rules).saveOptimizedPrompt(eq(null), eq(7L), eq(4), any(), eq("Second template"),
        eq(9L), eq("Second reason"), eq("{\"sampleId\":\"2\"}"), eq(Map.of(10L, 1L, 20L, 2L)));
    assertThatThrownBy(() -> controller.decide(null, 7L,
        new AiReviewOptimizationController.Decision(state.proposal().id(), 2)))
        .isInstanceOf(ApiException.class).hasMessageContaining("已处理");
  }

  @Test
  void retainingExistingRuleClearsProposalWithoutSaving() throws Exception {
    stubProposals();
    var state = waitForProposal();
    controller.decide(null, 7L, new AiReviewOptimizationController.Decision(state.proposal().id(), 0));

    assertThat(controller.current(null, 7L).status()).isEqualTo("idle");
    verify(rules, never()).saveOptimizedPrompt(any(), eq(7L), eq(4), any(), any(), eq(9L), any(), any(), any());
  }

  private void stubProposals() {
    when(feedback.getSample(null, 1L)).thenReturn(sample("1", "10", "training"));
    when(feedback.getSample(null, 2L)).thenReturn(sample("2", "20", "training"));
    when(agent.optimize(any(), any())).thenAnswer(invocation -> {
      var payload = invocation.<JsonNode>getArgument(0);
      assertThat(payload.path("ruleSnapshot").path("promptTemplate").asText()).isEqualTo("Published template");
      assertThat(payload.path("samples")).hasSize(2);
      var progress = invocation.<Consumer<JsonNode>>getArgument(1);
      progress.accept(mapper.createObjectNode().put("stage", "generating"));
      progress.accept(mapper.createObjectNode().put("stage", "baseline"));
      return mapper.readTree("""
          {"recommendedId":1,"choices":[
           {"id":1,"promptTemplate":"Improved template","reason":"First reason","screening":{"sampleId":"2"}},
           {"id":2,"promptTemplate":"Second template","reason":"Second reason","screening":{"sampleId":"2"}}]}
          """);
    });
  }

  private AiReviewOptimizationController.State waitForProposal() throws InterruptedException {
    assertThat(controller.optimize(null, 7L, request()).status()).isEqualTo("running");
    for (int i = 0; i < 100; i++) {
      var state = controller.current(null, 7L);
      if ("awaiting_decision".equals(state.status())) {
        return state;
      }
      Thread.sleep(25);
    }
    throw new AssertionError("Optimization did not return a proposal");
  }

  @Test
  void rejectsDifferentReviewsOfTheSameQuestionBeforeAnyModelCall() {
    when(feedback.getSample(null, 1L)).thenReturn(sample("1", "10", "training"));
    when(feedback.getSample(null, 2L)).thenReturn(sample("2", "10", "training"));

    assertThatThrownBy(() -> controller.optimize(null, 7L, request()))
        .isInstanceOfSatisfying(ApiException.class, failure ->
            assertThat(failure.getCode()).isEqualTo("AI_REVIEW_OPTIMIZATION_INVALID_INPUT"));
    verifyNoInteractions(agent);
  }

  @Test
  void rejectsAQuestionAlreadyReservedAsGoldBeforeAnyModelCall() {
    when(feedback.getSample(null, 1L)).thenReturn(sample("1", "10", "training"));
    when(repository.hasGoldForItem(10L)).thenReturn(true);

    assertThatThrownBy(() -> controller.optimize(null, 7L, request()))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("原题已有金标");
    verifyNoInteractions(agent);
  }

  private AiReviewOptimizationController.Request request() {
    return new AiReviewOptimizationController.Request(4, "9", List.of("1", "2"));
  }

  private AiReviewFeedbackSampleDetailResponse sample(String id, String itemId, String role) {
    var snapshot = mapper.createObjectNode();
    var input = snapshot.putObject("input");
    input.putObject("answerJson");
    input.putObject("schemaSnapshot");
    return new AiReviewFeedbackSampleDetailResponse(
        id, "1", 1, id, id, itemId, "9", "Task",
        "2", "7", 3, "QA", "approve", "Human reason", List.of("FALSE_REJECT"),
        null, null, null, snapshot, mapper.createObjectNode().put("decision", "REJECT"),
        "execution_snapshot", role, null, null, null);
  }
}
