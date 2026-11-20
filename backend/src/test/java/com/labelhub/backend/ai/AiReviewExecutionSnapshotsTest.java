package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import org.junit.jupiter.api.Test;

class AiReviewExecutionSnapshotsTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewExecutionSnapshots snapshots = new AiReviewExecutionSnapshots(mapper);
  private final ObjectNode input = snapshots.input("任务", mapper.createObjectNode(),
      mapper.createObjectNode().put("answer", "a"), mapper.createObjectNode());
  private final ObjectNode rule = mapper.createObjectNode().put("ruleId", "7").put("version", 1);

  @Test
  void acceptsLegacyNullAndReturnsDetachedValidSnapshot() {
    assertThat(snapshots.validate(null, input, rule, "model", "preview")).isNull();
    assertThat(snapshots.validate(mapper.nullNode(), input, rule, "model", "preview")).isNull();
    ObjectNode original = fixture();
    JsonNode result = validate(original);
    original.put("capturedAt", "changed");
    assertThat(result.path("capturedAt").asText()).isEqualTo("2026-11-20T08:00:00Z");
  }

  @Test
  void hashProtocolIgnoresKeyOrderButNotValuesOrArrayOrder() throws Exception {
    assertThat(snapshots.hash(mapper.readTree("{}")))
        .isEqualTo("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a");
    assertThat(snapshots.hash(mapper.readTree("{\"a\":[2,1],\"z\":{\"b\":2,\"a\":1}}")))
        .isEqualTo(snapshots.hash(mapper.readTree("{\"z\":{\"a\":1,\"b\":2},\"a\":[2,1]}")))
        .isNotEqualTo(snapshots.hash(mapper.readTree("{\"z\":{\"a\":1,\"b\":2},\"a\":[1,2]}")));
  }

  @Test
  void rejectsTamperedHashAndUnknownVersion() {
    ObjectNode badHash = fixture();
    ((ObjectNode) badHash.get("hashes")).put("prompt", "0".repeat(64));
    rejected(badHash);
    rejected(fixture().put("schemaVersion", 2));
    rejected(fixture().put("capturedAt", "invalid"));
  }

  @Test
  void rejectsDifferentInputAndRuleEvenAfterRehashing() {
    ObjectNode changedInput = fixture();
    ((ObjectNode) changedInput.get("input")).put("taskTitle", "其他任务");
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, changedInput);
    rejected(changedInput);
    ObjectNode changedRule = fixture();
    ((ObjectNode) changedRule.get("rule")).put("version", 2);
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, changedRule);
    rejected(changedRule);
  }

  @Test
  void rejectsCredentialsAndMismatchedModelsEvenAfterRehashing() {
    for (String endpoint : new String[]{"https://user:pass@example.test/responses",
        "https://example.test/responses?key=private", "https://example.test/responses#secret"}) {
      ObjectNode candidate = fixture();
      ((ObjectNode) candidate.get("model")).put("endpoint", endpoint);
      AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, candidate);
      rejected(candidate);
    }
    ObjectNode credentials = fixture();
    ((ObjectNode) credentials.get("model")).put("apiKey", "private");
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, credentials);
    rejected(credentials);
    ObjectNode otherModel = fixture();
    ((ObjectNode) otherModel.get("model")).put("model", "other");
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, otherModel);
    rejected(otherModel);
  }

  @Test
  void rejectsChangedPolicyAndUnexpectedSource() {
    ObjectNode changed = fixture();
    ((ObjectNode) changed.get("scoring")).put("roundingDecimals", 2);
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, changed);
    rejected(changed);
    rejected(fixture().put("source", "job"));
    rejected(fixture().put("apiKey", "private"));
  }

  @Test
  void acceptsExactlyOneRepairWithVerifiablePromptsAndFailureCode() {
    ObjectNode root = fixture();
    ObjectNode first = (ObjectNode) root.path("attempts").get(0);
    first.put("success", false).put("errorCode", "AGENT_OUTPUT_INVALID");
    ObjectNode second = first.deepCopy();
    second.put("phase", "repair").put("success", true).put("userPrompt", "题目与答案\n修复错误");
    second.remove("errorCode");
    ((com.fasterxml.jackson.databind.node.ArrayNode) root.get("attempts")).add(second);
    AiReviewExecutionSnapshotFixtures.refreshHashes(mapper, root);
    assertThat(validate(root).path("attempts").size()).isEqualTo(2);
    first.put("errorCode", "AGENT_TIMEOUT");
    rejected(root);
  }

  @Test
  void validatesJobIdentityAndRejectsForeignAnnotation() {
    ObjectNode root = fixture().put("source", "job");
    ((ObjectNode) root.get("identity")).put("taskId", "1").put("annotationId", "2").put("jobId", "3");
    snapshots.validate(root, input, rule, "model", "job");
    snapshots.validateIdentity(root, 1, 2, 3);
    assertThatThrownBy(() -> snapshots.validateIdentity(root, 1, 9, 3)).isInstanceOf(ApiException.class);
  }

  @Test
  void rejectsSnapshotWhoseFinalResponseDoesNotMatchStoredResult() {
    ObjectNode root = fixture();
    snapshots.validateResponse(root, root.path("attempts").get(0).get("rawResponse"));
    assertThatThrownBy(() -> snapshots.validateResponse(root, mapper.createObjectNode()))
        .isInstanceOf(ApiException.class);
  }

  private ObjectNode fixture() {
    return AiReviewExecutionSnapshotFixtures.create(mapper, input, rule, "preview");
  }

  private JsonNode validate(JsonNode candidate) {
    return snapshots.validate(candidate, input, rule, "model", "preview");
  }

  private void rejected(JsonNode candidate) {
    assertThatThrownBy(() -> validate(candidate)).isInstanceOfSatisfying(ApiException.class,
        exception -> {
          assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT");
          assertThat(exception.getMessage()).doesNotContain("private", "secret", "题目与答案");
        });
  }
}
