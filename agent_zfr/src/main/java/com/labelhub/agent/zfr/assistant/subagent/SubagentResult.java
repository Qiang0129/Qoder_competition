package com.labelhub.agent.zfr.assistant.subagent;

import com.labelhub.agent.zfr.runtime.llm.TokenUsageTotals;
import java.util.List;

/**
 * 一次子 Agent 复核的结果。
 *
 * 这是主助手汇总时的唯一输入：状态、结论、发现、建议和用量都在这里，
 * 不把子 Agent 的完整对话暴露给父模型，避免上下文再次膨胀。
 *
 * @param status     pass / warn / fail / incomplete / skipped / timeout / error
 * @param errorCode  失败时的稳定错误码
 * @param sessionId  子会话标识，子会话未落盘时为 null
 * @param usage      子会话自己的 token 用量，从未调用模型时为 EMPTY
 */
public record SubagentResult(
    String profileId,
    String displayName,
    String status,
    String summary,
    List<String> findings,
    List<String> suggestions,
    int steps,
    int toolCalls,
    long elapsedMs,
    String errorCode,
    String sessionId,
    TokenUsageTotals usage
) {

  public SubagentResult {
    findings = findings == null ? List.of() : List.copyOf(findings);
    suggestions = suggestions == null ? List.of() : List.copyOf(suggestions);
    usage = usage == null ? TokenUsageTotals.EMPTY : usage;
    sessionId = sessionId == null || sessionId.isBlank() ? null : sessionId;
  }

  public static SubagentResult findings(
      SubagentProfile profile,
      SubagentFindings value,
      int steps,
      int toolCalls,
      long elapsedMs
  ) {
    return new SubagentResult(
        profile.id(),
        profile.displayName(),
        value.status(),
        value.summary(),
        value.findings(),
        value.suggestions(),
        steps,
        toolCalls,
        elapsedMs,
        null,
        null,
        null
    );
  }

  /** 子 Agent 跑完但没有提交结构化结论：保留文本摘要，标记为不完整。 */
  public static SubagentResult incomplete(
      SubagentProfile profile,
      String summary,
      int steps,
      int toolCalls,
      long elapsedMs
  ) {
    return new SubagentResult(
        profile.id(),
        profile.displayName(),
        "incomplete",
        summary,
        List.of(),
        List.of(),
        steps,
        toolCalls,
        elapsedMs,
        "SUBAGENT_NO_FINDINGS",
        null,
        null
    );
  }

  public static SubagentResult failed(
      SubagentProfile profile,
      String status,
      String errorCode,
      String message,
      long elapsedMs
  ) {
    return new SubagentResult(
        profile.id(),
        profile.displayName(),
        status,
        message,
        List.of(),
        List.of(),
        0,
        0,
        elapsedMs,
        errorCode,
        null,
        null
    );
  }

  /**
   * 附上子会话标识与用量。
   *
   * 会话落盘与统计都不影响复核结论：拿不到就保持原结果，不编造数字。
   */
  public SubagentResult withUsage(String childSessionId, TokenUsageTotals childUsage) {
    return new SubagentResult(
        profileId,
        displayName,
        status,
        summary,
        findings,
        suggestions,
        steps,
        toolCalls,
        elapsedMs,
        errorCode,
        childSessionId,
        childUsage
    );
  }

  /** 是否产生了可用于汇总的结论。 */
  public boolean hasVerdict() {
    return "pass".equals(status) || "warn".equals(status) || "fail".equals(status);
  }

  /** 渲染给主助手阅读的紧凑文本。 */
  public String render() {
    StringBuilder builder = new StringBuilder();
    builder.append("### ").append(displayName).append("（").append(profileId).append("）\n");
    builder.append("- 状态：").append(statusLabel()).append('\n');
    builder.append("- 结论：").append(summary).append('\n');

    if (!findings.isEmpty()) {
      builder.append("- 发现：\n");
      for (String finding : findings) {
        builder.append("  - ").append(finding).append('\n');
      }
    }

    if (!suggestions.isEmpty()) {
      builder.append("- 建议：\n");
      for (String suggestion : suggestions) {
        builder.append("  - ").append(suggestion).append('\n');
      }
    }

    if (errorCode != null) {
      builder.append("- 错误码：").append(errorCode).append('\n');
    }

    builder.append("- 用量：步骤 ")
        .append(steps)
        .append("，工具调用 ")
        .append(toolCalls)
        .append("，耗时 ")
        .append(elapsedMs)
        .append("ms");

    if (usage.tracked()) {
      builder.append("，token 输入 ")
          .append(usage.inputTokens())
          .append(" / 输出 ")
          .append(usage.outputTokens())
          .append(" / 合计 ")
          .append(usage.totalTokens());
    }

    builder.append('\n');

    return builder.toString();
  }

  private String statusLabel() {
    return switch (status) {
      case "pass" -> "通过";
      case "warn" -> "有风险";
      case "fail" -> "未通过";
      case "incomplete" -> "结论不完整";
      case "skipped" -> "未派发";
      case "timeout" -> "超时";
      default -> "执行失败";
    };
  }
}
