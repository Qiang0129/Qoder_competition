package com.labelhub.agent.zfr.runtime.context;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;

/** 仅在完整工具组之间调用；新增模型资料须先写入日志。 */
public interface ModelContextContributor {
  void contribute(SessionLog session, ToolExecutionContext context, CancellationToken cancellation);

  /** 返回 true 时继续模型步骤，让模型消化新增资料；仍受原步骤预算约束。 */
  default boolean beforeTurnEnd(SessionLog session, ToolExecutionContext context, CancellationToken cancellation) {
    return false;
  }
}
