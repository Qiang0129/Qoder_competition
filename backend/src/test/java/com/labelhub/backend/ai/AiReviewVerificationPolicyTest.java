package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import org.junit.jupiter.api.Test;

/** 后端独立核验守卫口径：required 判定、伪造豁免拒绝与最终裁决降级。 */
class AiReviewVerificationPolicyTest {

  private final ObjectMapper mapper = new ObjectMapper();
  private final AiReviewVerificationPolicy policy = new AiReviewVerificationPolicy();

  @Test
  void requiredIsTriggeredByRejectRiskFlagsOrHighSeverityOnly() {
    JsonNode emptyFlags = mapper.createArrayNode();
    JsonNode emptyIssues = mapper.createArrayNode();
    assertThat(policy.required("PASS", emptyFlags, emptyIssues)).isFalse();
    assertThat(policy.required("NEED_HUMAN_REVIEW", emptyFlags, emptyIssues)).isFalse();
    assertThat(policy.required("REJECT", emptyFlags, emptyIssues)).isTrue();

    JsonNode riskFlags = mapper.createArrayNode().add("PROMPT_INJECTION_SUSPECTED");
    assertThat(policy.required("PASS", riskFlags, emptyIssues)).isTrue();

    // 设计口径：riskFlags 数组非空即触发核验，哪怕只含空白。
    JsonNode blankFlags = mapper.createArrayNode().add("  ");
    assertThat(policy.required("PASS", blankFlags, emptyIssues)).isTrue();
    JsonNode nullFlags = mapper.createArrayNode().addNull();
    assertThat(policy.required("PASS", nullFlags, emptyIssues)).isTrue();

    ArrayNode issues = mapper.createArrayNode();
    issues.addObject().put("fieldName", "answer").put("severity", "high");
    assertThat(policy.required("PASS", emptyFlags, issues)).isTrue();

    ArrayNode lowIssues = mapper.createArrayNode();
    lowIssues.addObject().put("fieldName", "answer").put("severity", "low");
    assertThat(policy.required("PASS", emptyFlags, lowIssues)).isFalse();
  }

  @Test
  void forgedRequiredMismatchIsRejected() {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("required", false);
    assertThatThrownBy(() -> policy.requireRequiredMatches(verification, true))
        .isInstanceOfSatisfying(ApiException.class,
            exception -> assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
    verification.put("required", true);
    assertThatThrownBy(() -> policy.requireRequiredMatches(verification, false))
        .isInstanceOf(ApiException.class);
    policy.requireRequiredMatches(verification, true);
  }

  @Test
  void finalDecisionKeepsSystemDecisionOnlyForConfirmedHighConfidence() {
    assertThat(policy.finalDecision(confirmed(0.8), "REJECT")).isEqualTo("REJECT");
    assertThat(policy.finalDecision(confirmed(1.0), "REJECT")).isEqualTo("REJECT");
    // 边界下方、disputed、unavailable 一律降级人工。
    assertThat(policy.finalDecision(confirmed(0.7999), "REJECT")).isEqualTo("NEED_HUMAN_REVIEW");
    assertThat(policy.finalDecision(disputed(0.9), "REJECT")).isEqualTo("NEED_HUMAN_REVIEW");
    ObjectNode unavailable = mapper.createObjectNode();
    unavailable.put("status", "unavailable");
    assertThat(policy.finalDecision(unavailable, "REJECT")).isEqualTo("NEED_HUMAN_REVIEW");
  }

  private ObjectNode confirmed(double confidence) {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("status", "confirmed").put("confidence", confidence);
    return verification;
  }

  @Test
  void applyKeepsCompatibleSnapshotsAndDowngradesUnconfirmed() {
    JsonNode emptyFlags = mapper.createArrayNode();
    JsonNode emptyIssues = mapper.createArrayNode();
    // v1/null 快照返回确定性基础裁决。
    assertThat(policy.apply(null, "REJECT", emptyFlags, emptyIssues)).isEqualTo("REJECT");
    ObjectNode v1 = mapper.createObjectNode().put("schemaVersion", 1);
    assertThat(policy.apply(v1, "PASS", emptyFlags, emptyIssues)).isEqualTo("PASS");

    ObjectNode v2 = mapper.createObjectNode().put("schemaVersion", 2);
    v2.set("verification", notRequiredVerification());
    assertThat(policy.apply(v2, "PASS", emptyFlags, emptyIssues)).isEqualTo("PASS");

    // 系统判定 required 且核验 confirmed 达标 → 保留系统裁决。
    ObjectNode confirmed = v2.deepCopy();
    confirmed.set("verification", confirmedVerification(0.9));
    JsonNode riskFlags = mapper.createArrayNode().add("  ");
    assertThat(policy.apply(confirmed, "REJECT", riskFlags, emptyIssues)).isEqualTo("REJECT");

    // required 但核验 disputed → 降级 NEED_HUMAN_REVIEW。
    ObjectNode disputed = v2.deepCopy();
    disputed.set("verification", confirmedVerification(0.95));
    ((ObjectNode) disputed.get("verification")).put("status", "disputed");
    assertThat(policy.apply(disputed, "REJECT", riskFlags, emptyIssues))
        .isEqualTo("NEED_HUMAN_REVIEW");
  }

  @Test
  void applyRejectsForgedExemptionOnV2Snapshot() {
    ObjectNode v2 = mapper.createObjectNode().put("schemaVersion", 2);
    v2.set("verification", notRequiredVerification());
    JsonNode riskFlags = mapper.createArrayNode().add("  ");
    JsonNode emptyIssues = mapper.createArrayNode();
    assertThatThrownBy(() -> policy.apply(v2, "PASS", riskFlags, emptyIssues))
        .isInstanceOfSatisfying(ApiException.class,
            exception -> assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_SNAPSHOT"));
  }

  private ObjectNode notRequiredVerification() {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("required", false).put("status", "not_required");
    return verification;
  }

  private ObjectNode confirmedVerification(double confidence) {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("required", true).put("status", "confirmed").put("confidence", confidence);
    return verification;
  }

  private ObjectNode disputed(double confidence) {
    ObjectNode verification = mapper.createObjectNode();
    verification.put("status", "disputed").put("confidence", confidence);
    return verification;
  }
}
