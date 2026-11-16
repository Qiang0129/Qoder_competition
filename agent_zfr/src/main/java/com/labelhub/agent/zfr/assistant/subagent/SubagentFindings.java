package com.labelhub.agent.zfr.assistant.subagent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 子 Agent 提交的结构化检查结论。
 *
 * 状态只有三档：pass / warn / fail。子 Agent 不允许输出「可能」「大概」这类
 * 无法汇总的结论：主助手需要能用一句话说明哪一方面通过、哪一方面有风险。
 *
 * @param status      结论状态
 * @param summary     一句话结论
 * @param findings    具体发现，最多 8 条
 * @param suggestions 修改建议，最多 6 条
 */
public record SubagentFindings(
    String status,
    String summary,
    List<String> findings,
    List<String> suggestions
) {

  private static final int MAX_SUMMARY_LENGTH = 600;
  private static final int MAX_FINDINGS = 8;
  private static final int MAX_SUGGESTIONS = 6;
  private static final int MAX_ITEM_LENGTH = 240;

  public SubagentFindings {
    status = normalizeStatus(status);
    summary = limit(summary, MAX_SUMMARY_LENGTH);

    if (summary.isBlank()) {
      throw new IllegalArgumentException("summary is required");
    }

    findings = normalizeItems(findings, MAX_FINDINGS);
    suggestions = normalizeItems(suggestions, MAX_SUGGESTIONS);
  }

  /** 解析模型提交的参数；不合法时抛出 IllegalArgumentException。 */
  public static SubagentFindings from(
      String status,
      String summary,
      List<String> findings,
      List<String> suggestions
  ) {
    return new SubagentFindings(status, summary, findings, suggestions);
  }

  private static String normalizeStatus(String value) {
    String normalized = value == null ? "" : value.trim().toLowerCase(Locale.ROOT);

    return switch (normalized) {
      case "pass", "warn", "fail" -> normalized;
      default -> throw new IllegalArgumentException(
          "status must be one of pass, warn, fail");
    };
  }

  private static List<String> normalizeItems(List<String> values, int maxItems) {
    if (values == null || values.isEmpty()) {
      return List.of();
    }

    List<String> normalized = new ArrayList<>();

    for (String value : values) {
      if (value == null) {
        continue;
      }

      String item = limit(value, MAX_ITEM_LENGTH);

      if (!item.isBlank()) {
        normalized.add(item);
      }
      if (normalized.size() == maxItems) {
        break;
      }
    }

    return List.copyOf(normalized);
  }

  private static String limit(String value, int maxLength) {
    String trimmed = value == null ? "" : value.trim().replace("\r\n", "\n");

    return trimmed.length() <= maxLength
        ? trimmed
        : trimmed.substring(0, maxLength) + "…";
  }
}
