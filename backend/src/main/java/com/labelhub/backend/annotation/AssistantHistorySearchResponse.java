package com.labelhub.backend.annotation;

import java.util.List;

/**
 * 历史检索结果：每个会话只返回一条最相关的命中片段。
 *
 * 片段是给人看的线索，agent 需要全文时再按 sessionKey + seq 读取。
 */
public record AssistantHistorySearchResponse(List<Hit> items, boolean hasMore) {

  /** 一条命中：sessionKey + seq 是后续读取全文的定位键。 */
  public record Hit(
      String sessionKey,
      String title,
      long seq,
      String eventType,
      String createdAt,
      String snippet) {}
}
