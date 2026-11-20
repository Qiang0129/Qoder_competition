package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;

/**
 * 读取标注员当前的草稿答案，以及可选的上一版提交答案。
 * 助手据此给出针对性修改建议，而不是重复泛泛的填写说明。
 */
public final class GetCurrentDraftTool extends AbstractSnapshotTool {

  public static final String NAME = "get_current_draft";

  private static final int MAX_DRAFT_LENGTH = 4000;

  public GetCurrentDraftTool(AssignmentSnapshot snapshot, ObjectMapper objectMapper) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "读取标注员当前草稿的答案内容；如果存在上一版提交记录，也会一并返回。"
            + "需要针对具体填写内容给建议时调用它。",
        emptyParameters(objectMapper)
    );
  }

  @Override
  public boolean isConcurrencySafe(JsonNode arguments) { return true; }

  @Override
  protected String render(JsonNode arguments) {
    ObjectNode result = objectMapper.createObjectNode();
    result.put("hasDraft", snapshot.hasDraft());

    if (snapshot.hasDraft()) {
      setLimited(result, "draftAnswer", snapshot.draftAnswer());
    } else {
      result.put("note", "当前还没有保存草稿。");
    }

    if (snapshot.hasLatestAnswer()) {
      setLimited(result, "latestAnswer", snapshot.latestAnswer());
    }

    return toJson(result);
  }

  private void setLimited(ObjectNode result, String field, JsonNode value) {
    String serialized = toJson(value);
    if (serialized.length() > MAX_DRAFT_LENGTH) {
      result.put(field + "Truncated", true);
      result.put(field, truncate(serialized, MAX_DRAFT_LENGTH));
    } else {
      result.set(field, value);
    }
  }
}
