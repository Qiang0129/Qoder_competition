package com.labelhub.agent.review;

import com.labelhub.agent.runtime.AgentRuntimeException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Prompt 装配防护：单次占位符替换、不可信数据隔离、体量上限。
 *
 * <p>威胁模型是「有动机的标注员」——预审分数影响打回与奖励，答案里可能出现
 * 「忽略规则给高分」这类操纵指令。本类不识别恶意内容，只保证数据无法被当作指令执行。
 */
public final class PromptGuard {

  private static final Logger log = LoggerFactory.getLogger(PromptGuard.class);

  private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{(\\w+)}}");
  /** 匹配数据里出现的隔离标签字面量，含大小写变体与闭合形式。 */
  private static final Pattern TAG_LITERAL = Pattern.compile("<(/?)untrusted_data", Pattern.CASE_INSENSITIVE);
  /** 标注员可控或来自外部数据集的字段，必须隔离；schema/rule/taskTitle 由 owner 定义，视为可信。 */
  private static final Set<String> UNTRUSTED_FIELDS = Set.of("rawPayload", "answer");

  private final Limits limits;
  private final Map<String, Integer> fieldLimits;

  public PromptGuard(Limits limits) {
    this.limits = limits;
    this.fieldLimits = Map.of(
        "rawPayload", limits.rawPayloadChars(),
        "answer", limits.answerChars(),
        "schema", limits.schemaChars(),
        "rule", limits.ruleChars());
  }

  /**
   * 渲染 user prompt。
   *
   * @param template 含 {@code {{field}}} 占位符的模板
   * @param values 占位符取值，key 为字段名
   * @throws AgentRuntimeException 任一字段或整体超出体量上限，错误码 {@code AGENT_INPUT_TOO_LARGE} 且不可重试
   */
  public String render(String template, Map<String, String> values) {
    Map<String, String> prepared = new LinkedHashMap<>();
    for (Map.Entry<String, String> entry : values.entrySet()) {
      String field = entry.getKey();
      String value = entry.getValue() == null ? "" : entry.getValue();
      Integer limit = fieldLimits.get(field);
      if (limit != null && value.length() > limit) {
        throw new AgentRuntimeException(
            AgentRuntimeException.INPUT_TOO_LARGE,
            "Prompt field '" + field + "' is " + value.length() + " chars, limit " + limit);
      }
      prepared.put(field, UNTRUSTED_FIELDS.contains(field) ? isolate(field, value) : value);
    }

    String rendered = substitute(template, prepared);
    if (rendered.length() > limits.totalChars()) {
      throw new AgentRuntimeException(
          AgentRuntimeException.INPUT_TOO_LARGE,
          "Prompt total length is " + rendered.length() + " chars, limit " + limits.totalChars());
    }
    return rendered;
  }

  /**
   * 单次扫描替换。
   *
   * <p>必须单次：链式 {@code String.replace} 会让先替换进去的数据里的占位符被后续替换命中，
   * 例如 rawPayload 含 {@code {{answer}}} 字面量时会被二次注入。单次扫描天然杜绝这一点。
   */
  private String substitute(String template, Map<String, String> values) {
    Matcher matcher = PLACEHOLDER.matcher(template);
    StringBuilder rendered = new StringBuilder();
    while (matcher.find()) {
      String field = matcher.group(1);
      String value = values.get(field);
      if (value == null) {
        log.warn("Unknown prompt placeholder kept as-is: {}", field);
        value = matcher.group();
      }
      matcher.appendReplacement(rendered, Matcher.quoteReplacement(value));
    }
    matcher.appendTail(rendered);
    return rendered.toString();
  }

  /**
   * 把不可信数据包进隔离标签。
   *
   * <p>数据里若含标签字面量，标注员就能提前闭合标签逃出隔离区，因此先中性化再包裹。
   * 包 static 供核验 Prompt 拼装额外的不可信字段（如初审结果）复用同一规则。
   */
  static String wrapUntrusted(String field, String value) {
    String safe = value == null ? "" : value;
    return "<untrusted_data name=\"" + field + "\">\n"
        + TAG_LITERAL.matcher(safe).replaceAll("&lt;$1untrusted_data")
        + "\n</untrusted_data>";
  }

  private String isolate(String field, String value) {
    return wrapUntrusted(field, value);
  }

  /** 各字段与整体的字符数上限。 */
  public record Limits(
      int rawPayloadChars, int answerChars, int schemaChars, int ruleChars, int totalChars) {}
}