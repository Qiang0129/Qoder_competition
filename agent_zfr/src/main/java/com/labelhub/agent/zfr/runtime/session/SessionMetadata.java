package com.labelhub.agent.zfr.runtime.session;

import java.util.Objects;

/**
 * 会话归属信息，只在首次落盘时写入，后续仅用于补全缺失字段。
 *
 * 这些字段全部来自 backend 已校验的作业快照，模型无法影响。
 *
 * @param agentCode    产生会话的 Agent 标识
 * @param assignmentId 作业 ID，未知时为 null
 * @param taskId       任务 ID，未知时为 null
 * @param itemId       数据项 ID，未知时为 null
 * @param labelerId    标注员 ID，未知时为 null
 * @param modelName    当轮使用的模型名，未知时为 null
 * @param title        会话标题，未知时为 null
 */
public record SessionMetadata(
    String agentCode,
    Long assignmentId,
    Long taskId,
    Long itemId,
    Long labelerId,
    String modelName,
    String title
) {

  public SessionMetadata {
    Objects.requireNonNull(agentCode, "agentCode");

    if (agentCode.isBlank()) {
      throw new IllegalArgumentException("agentCode must not be blank");
    }
  }

  /** 只带 Agent 标识的最小元数据，用于无法获取作业信息的场景。 */
  public static SessionMetadata of(String agentCode) {
    return new SessionMetadata(agentCode, null, null, null, null, null, null);
  }
}
