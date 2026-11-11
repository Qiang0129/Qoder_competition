package com.labelhub.agent.zfr.runtime.session;

/**
 * 追加事件时发现会话已被其他写入推进，说明同一个会话有两个并发驱动方。
 *
 * 出现该异常必须中止本轮，不能继续写内存日志，否则会与已提交事件分叉。
 */
public class SessionRevisionConflictException extends RuntimeException {

  private final long expectedRevision;
  private final long actualRevision;

  public SessionRevisionConflictException(
      String sessionId,
      long expectedRevision,
      long actualRevision
  ) {
    super("Session " + sessionId + " revision conflict: expected " + expectedRevision
        + " but was " + actualRevision);
    this.expectedRevision = expectedRevision;
    this.actualRevision = actualRevision;
  }

  public long expectedRevision() {
    return expectedRevision;
  }

  public long actualRevision() {
    return actualRevision;
  }
}
