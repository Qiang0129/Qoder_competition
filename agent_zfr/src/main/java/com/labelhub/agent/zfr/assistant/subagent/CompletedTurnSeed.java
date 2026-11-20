package com.labelhub.agent.zfr.assistant.subagent;

import com.labelhub.agent.zfr.runtime.session.*;
import com.labelhub.agent.zfr.runtime.llm.*;

/** 创建时固定的完成轮次可见资料，不复制工具凭证、系统授权、待执行消息或用量。 */
public record CompletedTurnSeed(int throughSeq, String text) {
  public static CompletedTurnSeed capture(SessionLog parent) {
    var events = parent.events();
    int end = -1;
    for (int i = 0; i < events.size(); i++) if (events.get(i).data() instanceof SessionEventData.TurnEnd) end = i;
    if (end < 0) return new CompletedTurnSeed(-1, "");
    StringBuilder text = new StringBuilder();
    // 在父轮开始前捕获；若调用方晚于当前轮压缩，仍只允许已完成且当前可见的消息，不回填已裁剪正文。
    int from = parent.visibleFromIndex() <= end ? parent.visibleFromIndex() : 0;
    if (from > 0 && parent.compactionSummary() != null) text.append("[此前摘要]\n").append(parent.compactionSummary()).append('\n');
    var derived = new java.util.HashMap<String, Message>();
    for (Message message : parent.deriveMessages()) derived.put(message.id(), message);
    for (int i = from; i <= end; i++) {
      Message raw = SessionLog.deriveMessage(events.get(i).data());
      Message message = raw == null ? null : derived.get(raw.id());
      if (message == null || message instanceof Message.System || message instanceof Message.Developer) continue;
      text.append('[').append(message.role()).append("] ");
      for (ContentBlock block : message.content()) if (block instanceof TextBlock part) text.append(part.text());
      text.append('\n');
    }
    // 明确披露大小裁剪，避免把不完整资料伪装为完整历史。
    String seed = text.toString();
    if (seed.length() > 24000) seed = "[历史资料过长，仅保留最后 24000 字符]\n" + seed.substring(seed.length() - 24000);
    return new CompletedTurnSeed(end, seed);
  }
}
