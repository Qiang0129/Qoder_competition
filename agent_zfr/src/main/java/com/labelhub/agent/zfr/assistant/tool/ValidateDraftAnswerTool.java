package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.validation.AssistantAnswerValidator;
import com.labelhub.agent.zfr.assistant.validation.AssistantAnswerValidator.ValidationReport;
import java.util.Objects;

/**
 * 校验草稿答案或模型给出的候选答案。
 *
 * 只做结构与约束校验，不会写入后端数据；是否采用仍由标注员决定。
 */
public final class ValidateDraftAnswerTool extends AbstractSnapshotTool {

  public static final String NAME = "validate_draft_answer";

  private final AssistantAnswerValidator validator;

  public ValidateDraftAnswerTool(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantAnswerValidator validator
  ) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "按照当前表单的必填、联动、选项、长度和格式规则校验答案。"
            + "不传 answer 时校验当前草稿；也可以把建议答案放进 answer 先自检，再给标注员。",
        parameters(objectMapper)
    );
    this.validator = Objects.requireNonNull(validator, "validator");
  }

  private static ObjectNode parameters(ObjectMapper mapper) {
    ObjectNode parameters = mapper.createObjectNode();
    parameters.put("type", "object");

    ObjectNode properties = parameters.putObject("properties");
    ObjectNode answer = properties.putObject("answer");
    answer.put("type", "object");
    answer.put("description", "待校验的答案对象，键为 fieldName；省略时校验当前草稿");

    parameters.putArray("required");
    parameters.put("additionalProperties", false);
    return parameters;
  }

  @Override
  public boolean isConcurrencySafe(JsonNode arguments) { return true; }

  @Override
  protected String render(JsonNode arguments) {
    JsonNode candidate = arguments.path("answer");
    boolean fromArgument = candidate.isObject();
    JsonNode target = fromArgument ? candidate : snapshot.draftAnswer();

    ValidationReport report = validator.validate(target, snapshot.fields());

    ObjectNode result = objectMapper.createObjectNode();
    result.put("valid", report.valid());
    result.put("source", fromArgument ? "argument" : "draft");
    result.put("fieldCount", report.fieldCount());

    result.set("errors", toArray(report.errors()));
    result.set("missingRequired", toArray(report.missingRequired()));
    result.set("hiddenFields", toArray(report.hiddenFields()));

    if (!fromArgument && !snapshot.hasDraft()) {
      result.put("note", "当前没有草稿，已按空答案校验；可把候选答案放进 answer 参数再校验。");
    }

    return toJson(result);
  }

  private ArrayNode toArray(Iterable<String> values) {
    ArrayNode array = objectMapper.createArrayNode();
    for (String value : values) {
      array.add(value);
    }
    return array;
  }
}
