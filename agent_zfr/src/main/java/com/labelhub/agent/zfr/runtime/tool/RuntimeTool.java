package com.labelhub.agent.zfr.runtime.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import java.util.concurrent.CompletionStage;

/**
 * 一个可以被工具运行层管理的具体工具。
 */
public interface RuntimeTool {

  /** 提供给模型的工具定义。注册期间，工具名称和定义应保持稳定。 */
  ToolSchema schema();

  /** 当前上下文是否允许使用这个工具。展示时检查一次，执行前还需要重新检查。 */
  boolean isAvailable(ToolExecutionContext context);

  /**
   * 检查解析后的工具参数。
   * 参数不合法时抛出 IllegalArgumentException。
   */
  void validateArguments(JsonNode arguments);

  /** 合作式执行预算；0 表示不限时，只有实际传递取消信号的工具才应声明。 */
  default long timeoutMs(JsonNode arguments) { return 0L; }

  /** 未明确审核共享依赖的工具一律独占，不能根据名称猜测。 */
  default boolean isConcurrencySafe(JsonNode arguments) { return false; }

  /**
   * 执行经过检查的工具调用。
   * 普通业务失败返回错误结果。
   */
  CompletionStage<ToolExecutionResult> execute(
      String callId,
      JsonNode arguments,
      ToolExecutionContext context,
      CancellationToken cancellation
  );
}
