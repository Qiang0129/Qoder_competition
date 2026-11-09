package com.labelhub.agent.zfr.runtime.session;

import java.time.Instant;
import java.util.Objects;

/**
 * 会话日志中的一条事件。
 *
 * @param seq       序号，从 0 开始连续分配，可直接作为快照下标
 * @param createdAt 写入时间
 * @param data      事件数据
 */
public record SessionEvent(
    int seq,
    Instant createdAt,
    SessionEventData data
) {

  public SessionEvent {
    if (seq < 0) {
      throw new IllegalArgumentException("seq must not be negative");
    }
    Objects.requireNonNull(createdAt, "createdAt");
    Objects.requireNonNull(data, "data");
  }
}
