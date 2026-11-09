package com.labelhub.agent.zfr.assistant.validation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;
import org.springframework.stereotype.Component;

/**
 * 标注助手侧的答案校验。
 *
 * 与 backend 的 AnswerValidationService 保持同一套规则：必填、联动隐藏、
 * 选项合法性、最大长度、JSON 合法性、附件结构与结构化 validator。
 * 这里只返回问题列表，不抛异常，便于工具把结果交给模型解释。
 */
@Component
public class AssistantAnswerValidator {

  private static final int MAX_REPORTED_ERRORS = 20;
  private static final int MAX_FILES_PER_FIELD = 10;
  private static final long MAX_FILE_SIZE_BYTES = 200L * 1024 * 1024;
  private static final Set<String> CHOICE_TYPES =
      Set.of("single_choice", "multi_choice", "tags");

  private static final Pattern EMOJI = Pattern.compile("[\\uD800-\\uDBFF][\\uDC00-\\uDFFF]");
  private static final Pattern LENGTH_BETWEEN =
      Pattern.compile("lengthBetween\\(value,\\s*(\\d+),\\s*(\\d+)\\)");

  private final ObjectMapper objectMapper;

  public AssistantAnswerValidator(ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  /** 校验结果；valid 为 true 时 errors 与 missingRequired 都为空。 */
  public record ValidationReport(
      boolean valid,
      List<String> errors,
      List<String> missingRequired,
      List<String> hiddenFields,
      int fieldCount
  ) {

    public ValidationReport {
      errors = List.copyOf(errors);
      missingRequired = List.copyOf(missingRequired);
      hiddenFields = List.copyOf(hiddenFields);
    }
  }

  public ValidationReport validate(JsonNode answers, ArrayNode fields) {
    List<String> errors = new ArrayList<>();
    List<String> missing = new ArrayList<>();
    Set<String> hidden = resolveHiddenFields(fields, answers);
    Set<String> conditionalRequired = resolveConditionalRequiredFields(fields, answers);

    List<JsonNode> flat = SchemaFieldTree.flattenFieldList(fields);

    for (JsonNode field : flat) {
      String semanticType = semanticType(field);
      if ("display".equals(semanticType) || "layout".equals(semanticType)) {
        continue;
      }

      String fieldName = text(field, "fieldName", "");
      if (fieldName.isBlank() || hidden.contains(fieldName)) {
        continue;
      }

      JsonNode value = answers == null ? null : answers.get(fieldName);
      String label = text(field, "label", fieldName);
      boolean required = field.path("required").asBoolean(false)
          || conditionalRequired.contains(fieldName);

      if (required && isEmptyAnswer(value)) {
        add(missing, label + " is required");
        continue;
      }

      int maxLength = field.path("maxLength").asInt(0);
      if (maxLength > 0 && value != null && value.isTextual()
          && value.asText().length() > maxLength) {
        add(errors, label + " exceeds max length " + maxLength);
      }

      if ("json".equals(semanticType) && value != null && value.isTextual()
          && !value.asText().isBlank()) {
        try {
          objectMapper.readTree(value.asText());
        } catch (JsonProcessingException failure) {
          add(errors, label + " is not valid JSON");
        }
      }

      validateChoice(semanticType, field, value, label, errors);
      validateFile(semanticType, value, label, errors);
      validateStructured(field, value, label, errors);
    }

    List<String> combined = new ArrayList<>(missing);
    combined.addAll(errors);

    return new ValidationReport(
        combined.isEmpty(),
        combined.stream().limit(MAX_REPORTED_ERRORS).toList(),
        missing.stream().limit(MAX_REPORTED_ERRORS).toList(),
        hidden.stream().sorted().toList(),
        flat.size()
    );
  }

  private Set<String> resolveHiddenFields(ArrayNode fields, JsonNode answers) {
    Set<String> hidden = new HashSet<>();
    applyReactionRules(fields, answers, hidden, null);
    return hidden;
  }

  private Set<String> resolveConditionalRequiredFields(ArrayNode fields, JsonNode answers) {
    Set<String> required = new HashSet<>();
    applyReactionRules(fields, answers, null, required);
    return required;
  }

  private void applyReactionRules(
      ArrayNode fields,
      JsonNode answers,
      Set<String> hidden,
      Set<String> required
  ) {
    if (hidden != null || required != null) {
      applyDisplayRequiredDefaults(fields, hidden, required);
    }

    for (JsonNode field : SchemaFieldTree.flattenFieldList(fields)) {
      JsonNode reactions = field.path("reactions");
      if (!reactions.isArray()) {
        continue;
      }

      for (JsonNode reaction : reactions) {
        String sourceField = text(reaction, "sourceField", "");
        JsonNode sourceValue = answers == null ? null : answers.get(sourceField);
        if (!matchesReaction(reaction, sourceValue, SchemaFieldTree.findField(fields, sourceField))) {
          continue;
        }

        String targetField = text(reaction, "targetField", "");
        String action = text(reaction, "action", "");

        if (hidden != null) {
          if ("hidden".equals(action)) {
            hidden.add(targetField);
          } else if ("visible".equals(action) || isDisplayRequiredAction(action)) {
            hidden.remove(targetField);
          }
        }

        if (required != null) {
          if (isDisplayRequiredAction(action)) {
            required.add(targetField);
          } else if ("optional".equals(action)) {
            required.remove(targetField);
          }
        }
      }
    }
  }

  private void applyDisplayRequiredDefaults(
      ArrayNode fields,
      Set<String> hidden,
      Set<String> required
  ) {
    for (JsonNode field : SchemaFieldTree.flattenFieldList(fields)) {
      JsonNode reactions = field.path("reactions");
      if (!reactions.isArray()) {
        continue;
      }

      for (JsonNode reaction : reactions) {
        String action = text(reaction, "action", "");
        if (!isDisplayRequiredAction(action)) {
          continue;
        }

        String targetField = text(reaction, "targetField", "");
        if (targetField.isBlank()) {
          continue;
        }

        if (hidden != null) {
          hidden.add(targetField);
        }
        if (required != null && !isStaticRequired(fields, targetField)) {
          required.remove(targetField);
        }
      }
    }
  }

  private boolean matchesReaction(JsonNode reaction, JsonNode value, JsonNode sourceField) {
    String operator = text(reaction, "operator", "");
    Set<String> expected = resolveExpectedValues(reaction, sourceField);

    switch (operator) {
      case "eq":
        return valueMatchesExpected(value, expected);
      case "ne":
        return !valueMatchesExpected(value, expected);
      case "empty":
        return isEmptyAnswer(value);
      case "notEmpty":
        return !isEmptyAnswer(value);
      case "includes":
        return includesValue(value, expected);
      default:
        return false;
    }
  }

  private Set<String> resolveExpectedValues(JsonNode reaction, JsonNode sourceField) {
    Set<String> values = new HashSet<>();
    String raw = text(reaction, "value", "");
    if (!raw.isBlank()) {
      values.add(raw);
    }

    if (sourceField != null) {
      JsonNode options = sourceField.path("options");
      if (options.isArray()) {
        for (JsonNode option : options) {
          String optionValue = text(option, "value", "");
          String optionLabel = text(option, "label", "");
          if (raw.equals(optionValue) || raw.equals(optionLabel)) {
            if (!optionValue.isBlank()) {
              values.add(optionValue);
            }
            if (!optionLabel.isBlank()) {
              values.add(optionLabel);
            }
          }
        }
      }
    }

    return values;
  }

  private void validateChoice(
      String semanticType,
      JsonNode field,
      JsonNode value,
      String label,
      List<String> errors
  ) {
    if (!CHOICE_TYPES.contains(semanticType) || isEmptyAnswer(value)) {
      return;
    }

    Set<String> allowed = new HashSet<>();
    JsonNode options = field.path("options");
    if (options.isArray()) {
      for (JsonNode option : options) {
        String optionValue = text(option, "value", "");
        if (!optionValue.isBlank()) {
          allowed.add(optionValue);
        }
      }
    }

    if ("single_choice".equals(semanticType)) {
      if (!value.isTextual() || !allowed.contains(value.asText())) {
        add(errors, label + " has invalid option");
      }
      return;
    }

    if (!value.isArray()) {
      add(errors, label + " must be an array");
      return;
    }

    for (JsonNode item : value) {
      if (!item.isTextual() || !allowed.contains(item.asText())) {
        add(errors, label + " has invalid option");
        return;
      }
    }
  }

  private void validateFile(
      String semanticType,
      JsonNode value,
      String label,
      List<String> errors
  ) {
    if (!"file".equals(semanticType) || isEmptyAnswer(value)) {
      return;
    }

    if (!value.isArray()) {
      add(errors, label + " must be an attachment array");
      return;
    }

    if (value.size() > MAX_FILES_PER_FIELD) {
      add(errors, label + " can contain at most " + MAX_FILES_PER_FIELD + " files");
      return;
    }

    for (JsonNode item : value) {
      if (!item.isObject()
          || !hasText(item, "fileId")
          || !hasText(item, "name")
          || !hasText(item, "mimeType")
          || !hasText(item, "checksum")
          || !isValidSize(item.path("size"))) {
        add(errors, label + " has invalid attachment metadata");
        return;
      }
    }
  }

  private void validateStructured(
      JsonNode field,
      JsonNode value,
      String label,
      List<String> errors
  ) {
    JsonNode validators = field.path("validators");
    if (validators.isArray()) {
      for (JsonNode validator : validators) {
        validateOneValidator(validator, value, label, errors);
      }
    }

    String legacyRegex = field.path("validations").path("regex").asText("");
    if (!legacyRegex.isBlank()) {
      validateRegex(legacyRegex, value, label, errors);
    }

    String customFn = field.path("validations").path("customFn").asText("");
    if ("noEmoji(value)".equals(customFn)) {
      validateNoEmoji(value, label, errors);
    } else if ("isJsonObject(value)".equals(customFn)) {
      validateJsonObject(value, label, errors);
    } else if (customFn.startsWith("lengthBetween")) {
      var matcher = LENGTH_BETWEEN.matcher(customFn);
      if (matcher.find()) {
        validateLengthBetween(
            value, label,
            Integer.parseInt(matcher.group(1)),
            Integer.parseInt(matcher.group(2)),
            errors
        );
      }
    }
  }

  private void validateOneValidator(
      JsonNode validator,
      JsonNode value,
      String label,
      List<String> errors
  ) {
    String type = text(validator, "type", "");
    switch (type) {
      case "regex":
        validateRegex(text(validator, "pattern", ""), value, label, errors);
        break;
      case "noEmoji":
        validateNoEmoji(value, label, errors);
        break;
      case "jsonObject":
        validateJsonObject(value, label, errors);
        break;
      case "lengthBetween":
        validateLengthBetween(
            value, label,
            validator.path("min").asInt(0),
            validator.path("max").asInt(Integer.MAX_VALUE),
            errors
        );
        break;
      default:
        add(errors, label + " has unsupported validator");
    }
  }

  private void validateRegex(
      String pattern,
      JsonNode value,
      String label,
      List<String> errors
  ) {
    if (isEmptyAnswer(value) || !value.isTextual()) {
      return;
    }

    try {
      if (!Pattern.compile(pattern).matcher(value.asText()).matches()) {
        add(errors, label + " format is invalid");
      }
    } catch (PatternSyntaxException failure) {
      add(errors, label + " validator regex is invalid");
    }
  }

  private void validateNoEmoji(JsonNode value, String label, List<String> errors) {
    if (isEmptyAnswer(value) || !value.isTextual()) {
      return;
    }
    if (EMOJI.matcher(value.asText()).find()) {
      add(errors, label + " cannot contain emoji");
    }
  }

  private void validateJsonObject(JsonNode value, String label, List<String> errors) {
    if (isEmptyAnswer(value) || !value.isTextual()) {
      return;
    }

    try {
      if (!objectMapper.readTree(value.asText()).isObject()) {
        add(errors, label + " must be a JSON object");
      }
    } catch (JsonProcessingException failure) {
      add(errors, label + " is not valid JSON");
    }
  }

  private void validateLengthBetween(
      JsonNode value,
      String label,
      int min,
      int max,
      List<String> errors
  ) {
    if (isEmptyAnswer(value) || !value.isTextual()) {
      return;
    }

    int length = value.asText().length();
    if (length < min || length > max) {
      add(errors, label + " length must be between " + min + " and " + max);
    }
  }

  private boolean isStaticRequired(ArrayNode fields, String fieldName) {
    JsonNode field = SchemaFieldTree.findField(fields, fieldName);
    return field != null && field.path("required").asBoolean(false);
  }

  private boolean isDisplayRequiredAction(String action) {
    return "visibleRequired".equals(action) || "required".equals(action);
  }

  private boolean valueMatchesExpected(JsonNode value, Set<String> expected) {
    return value != null && !expected.isEmpty() && expected.contains(value.asText());
  }

  private boolean includesValue(JsonNode value, Set<String> expected) {
    if (value == null || expected.isEmpty()) {
      return false;
    }

    if (value.isArray()) {
      for (JsonNode item : value) {
        if (expected.contains(item.asText())) {
          return true;
        }
      }
      return false;
    }

    return expected.stream().anyMatch(item -> value.asText().contains(item));
  }

  private boolean hasText(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isTextual() && !value.asText().isBlank();
  }

  private boolean isValidSize(JsonNode value) {
    long size;
    if (value.isIntegralNumber()) {
      size = value.asLong();
    } else if (value.isTextual()) {
      try {
        size = Long.parseLong(value.asText());
      } catch (NumberFormatException failure) {
        return false;
      }
    } else {
      return false;
    }
    return size >= 0 && size <= MAX_FILE_SIZE_BYTES;
  }

  private boolean isEmptyAnswer(JsonNode value) {
    return value == null
        || value.isNull()
        || (value.isTextual() && value.asText().isBlank())
        || (value.isArray() && value.isEmpty());
  }

  private String semanticType(JsonNode field) {
    String semanticType = text(field, "semanticType", "");
    if (!semanticType.isBlank()) {
      return semanticType;
    }
    return inferSemanticType(text(field, "kind", ""));
  }

  private String inferSemanticType(String kind) {
    switch (kind) {
      case "single-choice":
        return "single_choice";
      case "multi-choice":
        return "multi_choice";
      case "json-editor":
        return "json";
      case "file-upload":
        return "file";
      case "llm-trigger":
        return "llm";
      case "show-item":
        return "display";
      case "group":
      case "multi-tab":
        return "layout";
      default:
        return "text";
    }
  }

  private String text(JsonNode node, String field, String fallback) {
    if (node == null || field == null || !node.has(field) || node.get(field).isNull()) {
      return fallback;
    }
    JsonNode value = node.get(field);
    return value.isTextual() ? value.asText() : value.toString();
  }

  private void add(List<String> errors, String message) {
    if (errors.size() < MAX_REPORTED_ERRORS) {
      errors.add(message);
    }
  }
}
