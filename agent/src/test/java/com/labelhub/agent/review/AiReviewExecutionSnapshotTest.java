package com.labelhub.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.ModelConfig;
import org.junit.jupiter.api.Test;

class AiReviewExecutionSnapshotTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewExecutionSnapshot snapshots = new AiReviewExecutionSnapshot(mapper);

  @Test
  void sortsNestedObjectKeysButPreservesArrayOrder() throws Exception {
    assertThat(snapshots.hash(mapper.readTree("{\"z\":{\"b\":2,\"a\":1},\"a\":[2,1]}")))
        .isEqualTo(snapshots.hash(mapper.readTree("{\"a\":[2,1],\"z\":{\"a\":1,\"b\":2}}")))
        .isNotEqualTo(snapshots.hash(mapper.readTree("{\"a\":[1,2],\"z\":{\"a\":1,\"b\":2}}")));
    // 固定协议向量，独立于后端验证器的实现。
    assertThat(snapshots.hash(mapper.readTree("{}")))
        .isEqualTo("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a");
  }

  @Test
  void capturesOnlySafeModelParametersAndDeepCopiesInputs() {
    ObjectNode input = mapper.createObjectNode().put("taskTitle", "任务");
    ObjectNode rule = mapper.createObjectNode().put("version", 3);
    ObjectNode schema = mapper.createObjectNode().put("type", "object");
    ObjectNode result = snapshots.capture(model("https://user:password@example.test/v1?key=secret#token"),
        "system", "user", input, rule, schema, "labelhub_ai_review_result", null);
    input.put("taskTitle", "已修改");
    rule.put("version", 4);
    schema.put("type", "array");

    assertThat(result.path("input").path("taskTitle").asText()).isEqualTo("任务");
    assertThat(result.path("rule").path("version").asInt()).isEqualTo(3);
    assertThat(result.path("prompt").path("outputSchema").path("type").asText()).isEqualTo("object");
    assertThat(result.path("model").path("endpoint").asText()).isEqualTo("https://example.test/v1/responses");
    assertThat(result.toString()).doesNotContain("sk-private", "password", "secret", "#token", "apiKey");
    assertThat(result.path("hashes").size()).isEqualTo(5);
  }

  @Test
  void changesToInputRulePromptAndModelChangeTheirHashes() {
    ObjectNode input = mapper.createObjectNode().put("answerJson", "a");
    ObjectNode rule = mapper.createObjectNode().put("version", 1);
    ObjectNode first = capture(input, rule, "user", "https://one.test/v1");
    assertThat(first.path("hashes").path("input"))
        .isNotEqualTo(capture(input.deepCopy().put("answerJson", "b"), rule, "user", "https://one.test/v1")
            .path("hashes").path("input"));
    ObjectNode changedRule = capture(input, rule.deepCopy().put("version", 2), "user", "https://one.test/v1");
    assertThat(first.path("hashes").path("rule")).isNotEqualTo(changedRule.path("hashes").path("rule"));
    assertThat(first.path("hashes").path("scoring")).isNotEqualTo(changedRule.path("hashes").path("scoring"));
    assertThat(first.path("hashes").path("prompt"))
        .isNotEqualTo(capture(input, rule, "changed", "https://one.test/v1").path("hashes").path("prompt"));
    assertThat(first.path("hashes").path("model"))
        .isNotEqualTo(capture(input, rule, "user", "https://two.test/v1").path("hashes").path("model"));
  }

  @Test
  void unsafeEndpointFailsWithoutEchoingCredentials() {
    assertThatThrownBy(() -> capture(mapper.createObjectNode(), mapper.createObjectNode(),
        "user", "not-a-url?key=private"))
        .isInstanceOf(AgentRuntimeException.class)
        .hasMessage("Model endpoint cannot be captured safely")
        .hasNoCause();
  }

  @Test
  void preservesEncodedEndpointPathsAndFullUrlMode() {
    ModelConfig model = new ModelConfig("https://example.test/deployments/model%2Fone/responses?api-version=v1",
        true, "sk-private", "model", null, "responses", 120000);
    ObjectNode root = snapshots.capture(model, "system", "user", mapper.createObjectNode(),
        mapper.createObjectNode(), mapper.createObjectNode(), "labelhub_ai_review_result", null);
    assertThat(root.path("model").path("endpoint").asText())
        .isEqualTo("https://example.test/deployments/model%2Fone/responses");
    assertThat(root.path("model").path("reasoningEffort").isNull()).isTrue();
  }

  private ObjectNode capture(ObjectNode input, ObjectNode rule, String user, String endpoint) {
    return snapshots.capture(model(endpoint), "system", user, input, rule,
        mapper.createObjectNode(), "labelhub_ai_review_result", null);
  }

  private ModelConfig model(String endpoint) {
    return new ModelConfig(endpoint, false, "sk-private", "model", "high", "responses", 120000);
  }
}
