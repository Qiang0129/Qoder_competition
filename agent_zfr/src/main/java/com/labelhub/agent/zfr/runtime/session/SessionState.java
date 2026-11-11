package com.labelhub.agent.zfr.runtime.session;

import java.util.Map;
import java.util.Objects;

/**
 * 会话的可变状态快照。
 *
 * 事件日志本身只追加，压缩与裁剪通过这份状态恢复：
 * 重复启动时不需要重放压缩决策，也能得到与上次一致的模型历史。
 *
 * @param status            会话状态：active / completed / failed / aborted / interrupted
 * @param committedEvents   已提交的事件数量，即乐观锁版本号
 * @param visibleFromSeq    可见起点，之前的事件已被摘要替换
 * @param compactionSummary 压缩摘要，null 表示没有压缩过
 * @param prunedToolResults 被裁剪的工具结果，key 为事件序号
 * @param lastErrorCode     最近一次失败的错误码
 * @param lastErrorMessage  最近一次失败的说明
 */
public record SessionState(
    String status,
    long committedEvents,
    int visibleFromSeq,
    String compactionSummary,
    Map<Integer, String> prunedToolResults,
    String lastErrorCode,
    String lastErrorMessage
) {

  public static final String STATUS_ACTIVE = "active";
  public static final String STATUS_COMPLETED = "completed";
  public static final String STATUS_FAILED = "failed";
  public static final String STATUS_ABORTED = "aborted";
  public static final String STATUS_INTERRUPTED = "interrupted";

  public SessionState {
    Objects.requireNonNull(status, "status");

    if (status.isBlank()) {
      throw new IllegalArgumentException("status must not be blank");
    }
    if (committedEvents < 0 || visibleFromSeq < 0) {
      throw new IllegalArgumentException("Session offsets must not be negative");
    }

    prunedToolResults = prunedToolResults == null
        ? Map.of()
        : Map.copyOf(prunedToolResults);
  }

  /** 尚未写入任何事件的空会话。 */
  public static SessionState empty() {
    return new SessionState(STATUS_ACTIVE, 0, 0, null, Map.of(), null, null);
  }
}
