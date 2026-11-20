package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.interaction.AssistantInteractionRegistry;
import com.labelhub.agent.zfr.assistant.interaction.AssistantQuestion;
import com.labelhub.agent.zfr.assistant.interaction.AssistantUiBridge;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.tool.RuntimeTool;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * 向标注员主动提问，并阻塞等待回答。
 *
 * 存在取舍时让模型直接问一句，比让它猜一个假设再给建议更可靠：
 * 猜错会让标注员按照错误前提去填答案。工具把问题通过 SSE 推给前端，
 * 然后阻塞在注册表上；前端回答后由 HTTP 端点补全，循环继续下一步。
 */
public final class AskUserQuestionTool implements RuntimeTool {

  public static final String NAME = "ask_user_question";

  private static final int MAX_QUESTIONS = 3;
  private static final int MAX_OPTIONS = 6;
  private static final int MAX_TEXT_LENGTH = 200;

  private final ObjectMapper objectMapper;
  private final AssistantInteractionRegistry interactions;
  private final AssistantUiBridge bridge;
  private final long timeoutMs;
  private final ToolSchema schema;

  public AskUserQuestionTool(
      ObjectMapper objectMapper,
      AssistantInteractionRegistry interactions,
      AssistantUiBridge bridge,
      long timeoutMs
  ) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.interactions = Objects.requireNonNull(interactions, "interactions");
    this.bridge = bridge == null ? AssistantUiBridge.NONE : bridge;
    this.timeoutMs = timeoutMs;
    this.schema = new ToolSchema(
        NAME,
        "向标注员提出 1-3 个选择题以澄清模糊需求。"
            + "仅在信息缺失且会显著影响建议时使用；不要用它确认显而易见的事情，"
            + "也不要用它代替可以直接用工具查到的数据。调用后你会拿到标注员的选择再继续。",
        parametersSchema()
    );
  }

  @Override
  public long timeoutMs(JsonNode arguments) { return Math.max(1, timeoutMs); }

  @Override
  public ToolSchema schema() {
    return schema;
  }

  @Override
  public boolean isAvailable(ToolExecutionContext context) {
    return context != null;
  }

  @Override
  public void validateArguments(JsonNode arguments) {
    parse(arguments);
  }

  @Override
  public CompletionStage<ToolExecutionResult> execute(
      String callId,
      JsonNode arguments,
      ToolExecutionContext context,
      CancellationToken cancellation
  ) {
    List<AssistantQuestion> questions = parse(arguments);
    String requestId = UUID.randomUUID().toString();
    AssistantInteractionRegistry.Pending pending =
        interactions.register(context.sessionId(), requestId);

    try {
      bridge.questionAsked(callId, requestId, questions);
      String answer = pending.await(timeoutMs, cancellation);

      if (answer == null) {
        if (cancellation != null && cancellation.isCancelled()) {
          return completed(ToolExecutionResult.failure(
              "ASK_USER_ABORTED",
              "ASK_USER_ABORTED: 标注员已中断本次对话，提问没有收到回答"
          ));
        }

        return completed(ToolExecutionResult.failure(
            "ASK_USER_TIMEOUT",
            "ASK_USER_TIMEOUT: 标注员在 "
                + Math.max(1, timeoutMs / 1000)
                + " 秒内没有回答。请基于已有信息给出建议，并明确说明你采用的假设，"
                + "不要再次调用本工具"
        ));
      }

      return completed(ToolExecutionResult.success(List.of(new TextBlock(format(answer, questions)))));
    } finally {
      interactions.remove(requestId);
    }
  }

  private static CompletionStage<ToolExecutionResult> completed(ToolExecutionResult result) {
    return CompletableFuture.completedFuture(result);
  }

  /** 把前端回传的答案结构渲染成模型可直接读的一段文字。 */
  private String format(String raw, List<AssistantQuestion> questions) {
    JsonNode root;

    try {
      root = objectMapper.readTree(raw);
    } catch (JsonProcessingException invalid) {
      return "标注员已提交回答，但内容无法解析。请基于已有信息继续，并在回答中说明假设。";
    }

    if (root.path("skipped").asBoolean(false)) {
      return "标注员跳过了这次提问。请基于已有信息继续作答，说明你采用的假设，不要重复追问同一个问题。";
    }

    StringBuilder builder = new StringBuilder("标注员的回答：\n");
    int answered = 0;

    for (JsonNode answer : root.path("answers")) {
      String questionId = answer.path("questionId").asText("");
      String text = joinSelected(answer.path("selected"));
      String freeText = answer.path("freeText").asText("").trim();

      if (text.isBlank() && freeText.isBlank()) {
        continue;
      }

      answered++;
      builder.append(answered).append(". ")
          .append(questionText(questionId, questions))
          .append(" → ")
          .append(text.isBlank() ? freeText : text);

      if (!text.isBlank() && !freeText.isBlank()) {
        builder.append("；补充：").append(freeText);
      }

      builder.append('\n');
    }

    if (answered == 0) {
      return "标注员没有给出具体选择。请基于已有信息继续作答，并说明你采用的假设。";
    }

    builder.append("请据此继续，不要在回答里复述这些问题。");
    return builder.toString();
  }

  private static String questionText(String questionId, List<AssistantQuestion> questions) {
    for (AssistantQuestion question : questions) {
      if (question.id().equals(questionId)) {
        return question.question();
      }
    }

    return questionId.isBlank() ? "问题" : questionId;
  }

  private static String joinSelected(JsonNode selected) {
    if (!selected.isArray()) {
      return "";
    }

    List<String> values = new ArrayList<>();

    for (JsonNode item : selected) {
      String value = item.asText("").trim();

      if (!value.isBlank()) {
        values.add(value);
      }
    }

    return String.join("、", values);
  }

  /** 解析并校验问题列表；参数不合法时抛出 IllegalArgumentException。 */
  private List<AssistantQuestion> parse(JsonNode arguments) {
    if (arguments == null || !arguments.isObject()) {
      throw new IllegalArgumentException("arguments must be a JSON object");
    }

    JsonNode nodes = arguments.path("questions");

    if (!nodes.isArray() || nodes.isEmpty()) {
      throw new IllegalArgumentException("questions must be a non-empty array");
    }

    if (nodes.size() > MAX_QUESTIONS) {
      throw new IllegalArgumentException("at most " + MAX_QUESTIONS + " questions are allowed");
    }

    List<AssistantQuestion> questions = new ArrayList<>();
    int index = 0;

    for (JsonNode node : nodes) {
      index++;
      String question = limit(text(node, "question"));

      if (question.isBlank()) {
        throw new IllegalArgumentException("question text is required");
      }

      List<AssistantQuestion.Option> options = new ArrayList<>();
      JsonNode optionNodes = node.path("options");

      if (optionNodes.isArray()) {
        for (JsonNode optionNode : optionNodes) {
          String label = limit(text(optionNode, "label"));

          if (label.isBlank()) {
            continue;
          }

          options.add(new AssistantQuestion.Option(label, limit(text(optionNode, "description"))));
        }
      }

      if (options.size() > MAX_OPTIONS) {
        throw new IllegalArgumentException("at most " + MAX_OPTIONS + " options per question");
      }

      String id = limit(text(node, "id"));
      questions.add(new AssistantQuestion(
          id.isBlank() ? "q" + index : id,
          limit(text(node, "header")),
          question,
          node.path("multiSelect").asBoolean(false),
          options,
          node.path("allowFreeText").asBoolean(true)
      ));
    }

    return List.copyOf(questions);
  }

  private static String text(JsonNode node, String field) {
    JsonNode value = node.path(field);
    return value.isMissingNode() || value.isNull() ? "" : value.asText("");
  }

  private static String limit(String value) {
    String trimmed = value == null ? "" : value.trim();
    return trimmed.length() <= MAX_TEXT_LENGTH
        ? trimmed
        : trimmed.substring(0, MAX_TEXT_LENGTH);
  }

  /** 工具的 JSON Schema 参数定义；与 {@link #schema()} 区分，只描述参数部分。 */
  private ObjectNode parametersSchema() {
    ObjectNode parameters = objectMapper.createObjectNode();
    parameters.put("type", "object");

    ObjectNode properties = parameters.putObject("properties");
    ObjectNode questions = properties.putObject("questions");
    questions.put("type", "array");
    questions.put("minItems", 1);
    questions.put("maxItems", MAX_QUESTIONS);
    questions.put("description", "要问标注员的问题，按重要程度排序，最多 3 个");

    ObjectNode item = questions.putObject("items");
    item.put("type", "object");

    ObjectNode itemProperties = item.putObject("properties");
    itemProperties.putObject("id").put("type", "string")
        .put("description", "问题标识，稳定且简短，例如 tone 或 focus");
    itemProperties.putObject("header").put("type", "string")
        .put("description", "不超过 8 字的短标题");
    itemProperties.putObject("question").put("type", "string")
        .put("description", "问题正文，一句自然语言");
    itemProperties.putObject("multiSelect").put("type", "boolean")
        .put("description", "是否允许多选，默认单选");

    ObjectNode options = itemProperties.putObject("options");
    options.put("type", "array");
    options.put("maxItems", MAX_OPTIONS);
    options.put("description", "候选项，提供 2-4 个为宜；不给则只允许自由输入");

    ObjectNode optionItem = options.putObject("items");
    optionItem.put("type", "object");
    ObjectNode optionProperties = optionItem.putObject("properties");
    optionProperties.putObject("label").put("type", "string")
        .put("description", "选项文案，尽量不超过 12 字");
    optionProperties.putObject("description").put("type", "string")
        .put("description", "该选项的判定口径，可省略");
    ArrayNode optionRequired = optionItem.putArray("required");
    optionRequired.add("label");
    optionItem.put("additionalProperties", false);

    itemProperties.putObject("allowFreeText").put("type", "boolean")
        .put("description", "是否允许在选项之外自由输入，默认 true");

    ArrayNode itemRequired = item.putArray("required");
    itemRequired.add("question");
    item.put("additionalProperties", false);

    ArrayNode required = parameters.putArray("required");
    required.add("questions");
    parameters.put("additionalProperties", false);
    return parameters;
  }

  /** 供日志与排查使用的工具名比较，忽略大小写。 */
  public static boolean isAskUserQuestion(String name) {
    return name != null && NAME.equals(name.trim().toLowerCase(Locale.ROOT));
  }
}