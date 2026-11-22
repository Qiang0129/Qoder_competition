package com.labelhub.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.AgentTurnResult;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class AiReviewPromptOptimizationTest {

  private final ObjectMapper mapper = new ObjectMapper();

  @Test
  void screensBothCandidatesWithTheSameReservedCaseAndUsesMeasuredWinner() throws Exception {
    JsonNode request = request();
    AiReviewPromptOptimization optimizer = new AiReviewPromptOptimization(mapper, turn -> {
      assertThat(turn.strictOutputSchema()).isTrue();
      assertThat(turn.userPrompt()).contains("feedback visible").doesNotContain("reserved content");
      return response("Short {{answer}}", "Longer evidence-based rewrite {{answer}}");
    });
    List<String> replayed = new ArrayList<>();
    List<String> stages = new ArrayList<>();
    JsonNode result = optimizer.optimize(request, null, (rule, input) -> {
      assertThat(input.path("answerJson").asText()).isEqualTo("reserved content");
      String prompt = rule.path("promptTemplate").asText();
      replayed.add(prompt);
      return prompt.startsWith("Longer") ? "PASS" : "REJECT";
    }, stage -> stages.add(stage.path("stage").asText()));

    assertThat(replayed).containsExactly("Original {{answer}}", "Short {{answer}}",
        "Longer evidence-based rewrite {{answer}}");
    assertThat(stages).containsExactly("generating", "baseline", "replay", "replay");
    assertThat(result.path("choices")).hasSize(2);
    assertThat(result.path("recommendedId").asInt()).isEqualTo(2);
    assertThat(result.path("choices").get(1).path("screening").path("candidateDecision").asText()).isEqualTo("PASS");
  }

  @Test
  void flagsRegressionsAndDoesNotRunCandidatesWithChangedPlaceholders() throws Exception {
    AiReviewPromptOptimization optimizer = new AiReviewPromptOptimization(mapper,
        turn -> response("New {{answer}}", "Invalid {{rawPayload}}"));
    JsonNode result = optimizer.optimize(request(), null, (rule, input) ->
        rule.path("promptTemplate").asText().startsWith("Original") ? "PASS" : "REJECT", stage -> {});

    assertThat(result.path("recommendedId").asInt()).isZero();
    assertThat(result.path("choices")).hasSize(1);
    assertThat(result.path("choices").get(0).path("screening").path("regression").asBoolean()).isTrue();
  }

  @Test
  void rejectsResponsesThatContainNoUsableCandidate() throws Exception {
    AiReviewPromptOptimization optimizer = new AiReviewPromptOptimization(mapper,
        turn -> response("Original {{answer}}", "Altered with no input"));
    JsonNode request = request();

    assertThatThrownBy(() -> optimizer.optimize(request, null, (rule, input) -> {
      throw new AssertionError("no candidate should have been replayed");
    }, stage -> {}))
        .isInstanceOf(AgentRuntimeException.class)
        .hasMessage("no valid prompt candidate");
  }

  private JsonNode request() throws Exception {
    return mapper.readTree("""
        {
          "ruleSnapshot":{"promptTemplate":"Original {{answer}}"},
          "samples":[
            {"sampleId":"12","expectedDecision":"PASS","aiResult":{"decision":"REJECT"},
             "input":{"answerJson":"reserved content"}},
            {"sampleId":"13","expectedDecision":"PASS","aiResult":{"decision":"REJECT"},
             "input":{"answerJson":"feedback visible"}}
          ]
        }
        """);
  }

  private AgentTurnResult response(String first, String second) {
    var result = mapper.createObjectNode();
    result.putObject("candidateA").put("promptTemplate", first).put("reason", "first reason");
    result.putObject("candidateB").put("promptTemplate", second).put("reason", "second reason");
    return new AgentTurnResult(result.toString(), result, null, 0, 1);
  }
}
