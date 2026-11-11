package com.labelhub.agent.zfr.runtime.session;

import java.util.List;
import java.util.Objects;

/**
 * 存储层返回的会话快照：已提交事件 + 可变状态。
 *
 * @param events 按 seq 升序排列的事件，seq 必须从 0 开始连续
 * @param state  与会话表一致的状态
 */
public record SessionSnapshot(List<SessionEvent> events, SessionState state) {

  public SessionSnapshot {
    events = List.copyOf(Objects.requireNonNull(events, "events"));
    Objects.requireNonNull(state, "state");
  }

  /** 会话在存储层尚不存在。 */
  public static SessionSnapshot empty() {
    return new SessionSnapshot(List.of(), SessionState.empty());
  }
}
