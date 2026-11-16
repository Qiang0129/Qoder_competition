package com.labelhub.agent.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.runtime.AgentRuntimeException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * 预审结果的语义校验。
 *
 * <p>JSON Schema 只能约束结构，兼容网关也不保证严格模式；本类负责检查维度键、分数范围、
 * 评论与字段级问题的必要内容，避免非法结果进入后端。
 */
@Component
public final class AiReviewResultValidator {

  private static final int MAX_REPORTED_ERRORS = 5;

  private final AiReviewScoringPolicy scoringPolicy;

  public AiReviewResultValidator(AiReviewScoringPolicy scoringPolicy) {
    this.scoringPolicy = Objects.requireNonNull(scoringPolicy, "scoringPolicy");
  }

  /**
   * 校验结果并返回已校验的规则，供调用方直接计算分数。
   *
   * @throws AgentRuntimeException 规则非法时为 {@code AGENT_RULE_INVALID}，
   *     模型输出非法时为 {@code AGENT_OUTPUT_INVALID}
   */
  public AiReviewScoringPolicy.Rule validate(
      AiReviewLlmResult result,
      JsonNode ruleSnapshot
  ) {
    if (result == null) {
      throw outputInvalid("review result is required");
    }

    AiReviewScoringPolicy.Rule rule = scoringPolicy.validateRule(ruleSnapshot);
    scoringPolicy.score(result.scores(), rule);

    List<String> errors = new ArrayList<>();
    if (isBlank(result.comment())) {
      errors.add("comment must not be blank");
    }
    validateStringArray(result.riskFlags(), "riskFlags", errors);
    validateStringArray(result.evidence(), "evidence", errors);
    validateFieldIssues(result.fieldIssues(), errors);

    if (!errors.isEmpty()) {
      throw outputInvalid(String.join(
          "; ", errors.subList(0, Math.min(errors.size(), MAX_REPORTED_ERRORS))));
    }

    return rule;
  }

  private void validateStringArray(JsonNode value, String field, List<String> errors) {
    if (value == null || !value.isArray()) {
      errors.add(field + " must be an array");
      return;
    }
    for (JsonNode item : value) {
      if (item == null || !item.isTextual()) {
        errors.add(field + " must contain only strings");
        return;
      }
    }
  }

  private void validateFieldIssues(JsonNode fieldIssues, List<String> errors) {
    if (fieldIssues == null || !fieldIssues.isArray()) {
      errors.add("fieldIssues must be an array");
      return;
    }

    for (JsonNode issue : fieldIssues) {
      if (issue == null || !issue.isObject()) {
        errors.add("fieldIssues item must be an object");
        continue;
      }

      String fieldName = text(issue, "fieldName");
      if (fieldName.isBlank()) {
        errors.add("fieldIssues.fieldName must not be blank");
      }

      String severity = text(issue, "severity");
      if (!List.of("high", "medium", "low").contains(severity)) {
        errors.add("fieldIssues.severity must be high, medium or low");
      }

      if (text(issue, "issueType").isBlank()) {
        errors.add("fieldIssues.issueType must not be blank");
      }
      if (text(issue, "message").isBlank()) {
        errors.add("fieldIssues.message must not be blank");
      }
      if ("high".equals(severity) && text(issue, "evidence").isBlank()) {
        errors.add("fieldIssues.evidence is required for high severity");
      }
    }
  }

  private String text(JsonNode node, String field) {
    JsonNode value = node.get(field);
    return value != null && value.isTextual() ? value.asText() : "";
  }

  private boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private AgentRuntimeException outputInvalid(String message) {
    return new AgentRuntimeException(
        AgentRuntimeException.OUTPUT_INVALID, message, null, true);
  }
}
