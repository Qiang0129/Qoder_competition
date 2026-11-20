package com.labelhub.backend.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.backend.auth.ApiException;
import java.util.Locale;
import org.springframework.http.HttpStatus;

/**
 * 后端权威的证据核验守卫口径：生产 complete 与离线 A/B 共用。
 *
 * <p>是否需要核验由系统算分结果与 Agent 上报的风险字段独立判定，不信任 Agent 自报 required；
 * 最终裁决只允许保留系统裁决或降级为 NEED_HUMAN_REVIEW，总分与维度分数不变。
 */
final class AiReviewVerificationPolicy {

  /** confirmed 且自报置信度不低于该值才保留原裁决。 */
  static final double CONFIRMED_CONFIDENCE_THRESHOLD = 0.8;

  /**
   * 系统判定是否必须核验：REJECT、非空 riskFlags（数组非空即算，哪怕只含空白）或
   * 任意 severity=high 的 fieldIssues。普通 PASS / NEED_HUMAN_REVIEW 不强制核验。
   */
  boolean required(String systemDecision, JsonNode riskFlags, JsonNode fieldIssues) {
    return "REJECT".equals(systemDecision) || hasRiskFlag(riskFlags) || hasHighSeverityIssue(fieldIssues);
  }

  /**
   * v2 快照的 required 必须与系统判定一致，伪造豁免（该核验却报 not_required）直接拒绝。
   */
  void requireRequiredMatches(JsonNode verification, boolean systemRequired) {
    if (verification.path("required").asBoolean(false) != systemRequired) {
      throw invalidSnapshot();
    }
  }

  /**
   * 核验守卫：仅当 confirmed 且自报置信度达标时保留系统裁决，否则降级 NEED_HUMAN_REVIEW。
   * 调用前须已通过 requireRequiredMatches 且系统判定 required=true。
   */
  String finalDecision(JsonNode verification, String systemDecision) {
    JsonNode confidence = verification.path("confidence");
    boolean confirmed = "confirmed".equals(verification.path("status").asText())
        && confidence.isNumber()
        && Double.isFinite(confidence.asDouble())
        && confidence.asDouble() >= CONFIRMED_CONFIDENCE_THRESHOLD;
    return confirmed ? systemDecision : "NEED_HUMAN_REVIEW";
  }

  /**
   * 统一守卫入口（生产 complete 与离线 A/B 共用）：required 独立判定，v1/null 快照
   * 返回确定性基础裁决，v2 快照校验 required 一致性并按核验结果裁决。
   */
  String apply(JsonNode executionSnapshot, String systemDecision, JsonNode riskFlags, JsonNode fieldIssues) {
    boolean systemRequired = required(systemDecision, riskFlags, fieldIssues);
    if (executionSnapshot == null || executionSnapshot.isNull()
        || executionSnapshot.path("schemaVersion").asInt(0) < 2) {
      // v1/null 兼容路径：无核验记录可校验，保留系统裁决。
      return systemDecision;
    }
    JsonNode verification = executionSnapshot.path("verification");
    requireRequiredMatches(verification, systemRequired);
    if (!systemRequired) {
      return systemDecision;
    }
    return finalDecision(verification, systemDecision);
  }

  private boolean hasRiskFlag(JsonNode riskFlags) {
    if (riskFlags == null || !riskFlags.isArray()) {
      return false;
    }
    // 设计口径：数组非空即触发核验，哪怕只含空白或 null 条目。
    return riskFlags.size() > 0;
  }

  private boolean hasHighSeverityIssue(JsonNode fieldIssues) {
    if (fieldIssues == null || !fieldIssues.isArray()) {
      return false;
    }
    for (JsonNode issue : fieldIssues) {
      if (issue != null && issue.isObject()
          && "high".equals(issue.path("severity").asText("").trim().toLowerCase(Locale.ROOT))) {
        return true;
      }
    }
    return false;
  }

  private ApiException invalidSnapshot() {
    // 错误正文不回显输入、Prompt 或可能携带的凭据。
    return new ApiException(HttpStatus.BAD_REQUEST, "INVALID_AI_REVIEW_SNAPSHOT",
        "ai review execution snapshot is invalid or does not match this result");
  }
}
