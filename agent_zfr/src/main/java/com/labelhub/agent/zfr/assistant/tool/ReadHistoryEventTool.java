package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.history.AssistantHistoryClient;
import com.labelhub.agent.zfr.assistant.history.AssistantHistoryClient.HistoryEvent;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;

/**
 * 读取一条历史事件的原文。
 *
 * 检索只返回片段，确认相关后再按 sessionKey + seq 取全文；
 * backend 会再次校验该会话属于当前标注员。
 */
public final class ReadHistoryEventTool extends AbstractSnapshotTool {

  public static final String NAME = "read_history_event";

  private static final int MAX_PAYLOAD_LENGTH = 8000;
  private static final int MAX_SESSION_KEY_LENGTH = 128;

  private final AssistantHistoryClient historyClient;
  private final String labelerId;

  public ReadHistoryEventTool(
      AssignmentSnapshot snapshot,
      ObjectMapper objectMapper,
      AssistantHistoryClient historyClient,
      String labelerId
  ) {
    super(
        snapshot,
        objectMapper,
        NAME,
        "按 sessionKey 和 seq 读取一条历史事件的完整内容；seq 来自 search_history 的结果。",
        parameters(objectMapper)
    );
    this.historyClient = historyClient;
    this.labelerId = labelerId;
  }

  @Override
  public void validateArguments(JsonNode arguments) {
    super.validateArguments(arguments);

    String sessionKey = arguments.path("sessionKey").asText("").trim();

    if (sessionKey.isEmpty() || sessionKey.length() > MAX_SESSION_KEY_LENGTH) {
      throw new IllegalArgumentException("sessionKey 不合法");
    }

    JsonNode seq = arguments.path("seq");

    if (!seq.isIntegralNumber() || seq.asLong() < 0) {
      throw new IllegalArgumentException("seq 需为非负整数");
    }
  }

  @Override
  protected String render(JsonNode arguments) {
    long ownerId = requireOwnerId();
    String sessionKey = arguments.path("sessionKey").asText("").trim();
    long seq = arguments.path("seq").asLong();

    HistoryEvent event = historyClient.read(ownerId, sessionKey, seq);

    ObjectNode result = objectMapper.createObjectNode();
    result.put("sessionKey", event.sessionKey());
    result.put("seq", event.seq());
    result.put("eventType", event.eventType());
    result.put("createdAt", event.createdAt());
    result.put("payload", truncate(event.payload(), MAX_PAYLOAD_LENGTH));
    return toJson(result);
  }

  private long requireOwnerId() {
    try {
      return Long.parseLong(labelerId == null ? "" : labelerId.trim());
    } catch (NumberFormatException invalid) {
      throw new IllegalStateException("当前会话缺少标注员身份，无法读取历史");
    }
  }

  private static ObjectNode parameters(ObjectMapper mapper) {
    ObjectNode parameters = mapper.createObjectNode();
    parameters.put("type", "object");

    ObjectNode properties = parameters.putObject("properties");
    properties.putObject("sessionKey")
        .put("type", "string")
        .put("description", "历史会话键，取自 search_history 的结果");
    properties.putObject("seq")
        .put("type", "integer")
        .put("description", "事件序号，取自 search_history 的结果");

    parameters.putArray("required").add("sessionKey").add("seq");
    parameters.put("additionalProperties", false);
    return parameters;
  }
}
