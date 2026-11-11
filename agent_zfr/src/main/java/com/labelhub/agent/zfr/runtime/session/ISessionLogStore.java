package com.labelhub.agent.zfr.runtime.session;

import java.util.List;

/**
 * 会话事件日志的持久化端口。
 *
 * 语义与参考实现一致：
 * 1. load 只读，返回已提交事件与状态；
 * 2. append 必须校验 expectedRevision（已提交事件数），不匹配即视为并发写入；
 * 3. 事件只能追加，压缩与裁剪通过 saveState 更新状态，不修改历史事件。
 */
public interface ISessionLogStore {

  /** 读取会话；不存在时返回 {@link SessionSnapshot#empty()}。 */
  SessionSnapshot load(String sessionId);

  /**
   * 追加一批事件。
   *
   * 实现必须保证「版本校验 + 事件写入」在同一事务内完成；
   * 版本不匹配时抛出 {@link SessionRevisionConflictException}。
   *
   * @param sessionId        会话标识
   * @param metadata         首次写入时用于创建会话的归属信息
   * @param expectedRevision 调用方认为已提交的事件数量
   * @param events           待追加事件，序号必须与 expectedRevision 连续
   */
  void append(
      String sessionId,
      SessionMetadata metadata,
      long expectedRevision,
      List<SessionEvent> events
  );

  /** 保存可变状态：压缩进度、工具结果裁剪、最终状态与错误摘要。 */
  void saveState(String sessionId, SessionMetadata metadata, SessionState state);
}
