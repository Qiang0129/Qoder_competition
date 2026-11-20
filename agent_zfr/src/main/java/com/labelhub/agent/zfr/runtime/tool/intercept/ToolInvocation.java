package com.labelhub.agent.zfr.runtime.tool.intercept;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import java.util.Objects;

/** 策略读取可信上下文；参数返回副本，策略不能偷偷修改后续工具参数。 */
public record ToolInvocation(ToolCallBlock call, JsonNode arguments,
    ToolExecutionContext context, CancellationToken cancellation) {
  public ToolInvocation {
    Objects.requireNonNull(call); Objects.requireNonNull(context); Objects.requireNonNull(cancellation);
    arguments = Objects.requireNonNull(arguments).deepCopy();
  }
  @Override public JsonNode arguments() { return arguments.deepCopy(); }
}
