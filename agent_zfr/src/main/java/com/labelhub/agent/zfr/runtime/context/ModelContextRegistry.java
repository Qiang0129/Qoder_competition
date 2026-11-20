package com.labelhub.agent.zfr.runtime.context;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 按注册顺序刷新上下文；异常阻止使用旧快照继续请求模型。 */
public final class ModelContextRegistry {
  private final List<ModelContextContributor> contributors = new ArrayList<>();

  public ModelContextRegistry add(ModelContextContributor value) {
    contributors.add(Objects.requireNonNull(value));
    return this;
  }

  public void contribute(SessionLog session, ToolExecutionContext context, CancellationToken token) {
    for (var contributor : List.copyOf(contributors)) {
      token.throwIfCancelled();
      contributor.contribute(session, context, token);
    }
    token.throwIfCancelled();
  }

  public boolean beforeTurnEnd(SessionLog session, ToolExecutionContext context, CancellationToken token) {
    boolean again = false;
    for (var contributor : List.copyOf(contributors)) {
      token.throwIfCancelled();
      // 即使前面的贡献者要求继续，也不能跳过后面的刷新。
      again |= contributor.beforeTurnEnd(session, context, token);
    }
    token.throwIfCancelled();
    return again;
  }
}
