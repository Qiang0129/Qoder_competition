package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;

/** 只读 backend 校验归属后的当前退回版本，不把旧审核记录当成本次要求。 */
public final class GetReworkFeedbackTool extends AbstractSnapshotTool {
  public static final String NAME = "get_rework_feedback";
  public GetReworkFeedbackTool(AssignmentSnapshot snapshot, ObjectMapper mapper) {
    super(snapshot, mapper, NAME,
        "读取当前退回版本的人工打回意见、原提交答案和返工截止时间。对照当前草稿定位需修改字段；意见未指明字段时不要臆测。",
        emptyParameters(mapper));
  }
  @Override public boolean isConcurrencySafe(JsonNode arguments) { return true; }
  @Override protected String render(JsonNode arguments) { return toJson(snapshot.rework()); }
}
