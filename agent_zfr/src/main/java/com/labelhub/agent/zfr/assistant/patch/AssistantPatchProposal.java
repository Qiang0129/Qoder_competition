package com.labelhub.agent.zfr.assistant.patch;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.List;
import java.util.Objects;

/**
 * 一组等待标注员确认的字段修改建议。
 *
 * 建议只是结构化结果，不会被 agent 直接写入草稿：
 * 前端展示后由标注员点「应用到草稿」，再走页面原有的保存流程。
 */
public record AssistantPatchProposal(
    String proposalId,
    String callId,
    String summary,
    List<Item> items
) {

  public AssistantPatchProposal {
    Objects.requireNonNull(proposalId, "proposalId");
    Objects.requireNonNull(callId, "callId");
    Objects.requireNonNull(summary, "summary");
    items = List.copyOf(items);

    if (items.isEmpty()) {
      throw new IllegalArgumentException("items must not be empty");
    }
  }

  /** 单条字段建议；value 保持 JSON 原样，由前端按字段类型渲染。 */
  public record Item(
      String fieldPath,
      String label,
      JsonNode value,
      String reason,
      Double confidence,
      JsonNode evidence,
      JsonNode ruleBasis
  ) {}
}
