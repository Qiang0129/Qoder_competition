package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.patch.AssistantEvidence;

/**
 * 读取原题数据（已脱敏）。
 * 媒体地址只返回占位符，模型无法据此访问外部资源。
 */
public final class GetItemContentTool extends AbstractSnapshotTool {

  public static final String NAME = "get_item_content";

  private static final int MAX_CONTENT_LENGTH = 6000;

  public GetItemContentTool(AssignmentSnapshot snapshot, ObjectMapper objectMapper) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "读取当前题目的原题数据（文本、图片说明、视频描述等多模态字段）。"
            + "回答需要引用题目内容时调用它，不要凭空猜测题目。",
        emptyParameters(objectMapper)
    );
  }

  @Override
  public boolean isConcurrencySafe(JsonNode arguments) { return true; }

  @Override
  protected String render(JsonNode arguments) {
    ObjectNode result = objectMapper.createObjectNode();
    result.put("mediaType", snapshot.mediaType());

    String raw = toJson(snapshot.maskedRawPayload());
    if (raw.length() > MAX_CONTENT_LENGTH) {
      result.put("truncated", true);
      result.put("content", truncate(raw, MAX_CONTENT_LENGTH));
    } else {
      result.put("truncated", false);
      result.set("content", snapshot.maskedRawPayload());
    }

    result.set("evidenceSources", AssistantEvidence.sources(snapshot, objectMapper));
    result.put("evidenceHint", "excerpt 仅为可引用原文片段，位置相对 content；图片/视频地址不构成内容证据");
    return toJson(result);
  }
}
