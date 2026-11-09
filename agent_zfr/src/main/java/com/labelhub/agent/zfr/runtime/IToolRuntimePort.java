package com.labelhub.agent.zfr.runtime;

import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import java.util.List;
import java.util.concurrent.CompletionStage;

/**
 * Loop 使用的工具运行接口。
 */
public interface IToolRuntimePort {

  /** 获取当前上下文可提供给模型的工具定义。 */
  List<ToolSchema> schemas(ToolExecutionContext context);

  /**
   * 执行一次模型提出的工具调用。
   *
   * 实现方负责查找工具、解析和验证参数、检查执行权限，以及响应取消信号。
   * 普通工具失败作为错误结果返回；调度异常通过异步异常传播。
   */
  CompletionStage<ToolExecutionResult> execute(
      ToolCallBlock call,
      ToolExecutionContext context,
      CancellationToken cancellation
  );
}
