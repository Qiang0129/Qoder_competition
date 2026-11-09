package com.labelhub.agent.zfr.runtime;

import com.labelhub.agent.zfr.runtime.llm.GenerateOptions;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import java.util.concurrent.Flow;

/**
 * Loop 使用的模型运行接口。
 * 具体实现负责模型协议转换、网络请求和流式数据转换。
 */
@FunctionalInterface
public interface ILlmRuntimePort {

  /**
   * 创建一次模型调用的数据流。
   *
   * 实现方需要响应取消信号并取消底层请求，在操作结束时解除取消回调，
   * 将可识别的模型失败转换为 Finish(Error)；完整消费的流以一个 Finish 分片结束。
   */
  Flow.Publisher<StreamChunk> stream(
      GenerateOptions request,
      CancellationToken cancellation
  );
}
