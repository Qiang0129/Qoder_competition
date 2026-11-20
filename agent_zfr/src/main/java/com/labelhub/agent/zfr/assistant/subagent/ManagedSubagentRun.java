package com.labelhub.agent.zfr.assistant.subagent;

import com.labelhub.agent.zfr.runtime.ReactLoopAgent;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.assistant.model.ModelRuntimeConfig;

/** 同一子会话的进程内句柄；只由任务管理器在单次 activation 内更新。 */
public final class ManagedSubagentRun {
  final String sessionId;
  final CompletedTurnSeed seed;
  volatile SessionLog session;
  volatile ReactLoopAgent agent;
  ModelRuntimeConfig model;
  int usageFrom;
  public ManagedSubagentRun(String sessionId, CompletedTurnSeed seed) { this.sessionId = sessionId; this.seed = seed; }
}
