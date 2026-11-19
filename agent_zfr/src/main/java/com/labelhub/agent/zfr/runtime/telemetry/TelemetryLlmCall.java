package com.labelhub.agent.zfr.runtime.telemetry;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.ILlmRuntimePort;
import com.labelhub.agent.zfr.runtime.llm.FinishReason;
import com.labelhub.agent.zfr.runtime.llm.GenerateOptions;
import com.labelhub.agent.zfr.runtime.llm.LlmCallResult;
import com.labelhub.agent.zfr.runtime.llm.LlmStreamSubscriber;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;

/**
 * 聊天与摘要共用的单次模型计量。
 *
 * 只有这里知道「模型请求」这个观察单元的边界：开始于订阅之前，结束于
 * 异步结果完成或异常。取消、异常与正常结束都只结算一次；首个可展示增量
 * 单独记时间点，用来区分「网关排队」与「模型出字慢」。
 *
 * 记录的都是分类信息：供应商、模型名、尝试序号、结束原因、token 数量。
 * 提示词、回答正文与工具参数一律不进观察字段。
 */
public final class TelemetryLlmCall {

  private TelemetryLlmCall() {
  }

  public static CompletionStage<LlmCallResult> collect(
      ILlmRuntimePort llm,
      GenerateOptions request,
      CancellationToken cancellation,
      Consumer<StreamChunk> observer,
      IRuntimeTelemetry telemetry,
      IRuntimeTelemetry.Operation parent,
      String purpose,
      int attempt
  ) {
    IRuntimeTelemetry safe = SafeRuntimeTelemetry.wrap(telemetry);
    IRuntimeTelemetry.Operation operation = safe.start(
        IRuntimeTelemetry.Kind.MODEL,
        parent,
        Map.of(
            "gen_ai.provider.name", request.provider(),
            "gen_ai.request.model", request.model(),
            "labelhub.model.purpose", purpose,
            "labelhub.model.attempt", attempt
        ));

    LlmStreamSubscriber subscriber;

    try {
      subscriber = new LlmStreamSubscriber(cancellation, chunk -> {
        if (isOutput(chunk)) {
          operation.firstOutput();
        }
        if (chunk instanceof StreamChunk.Usage usage) {
          operation.usage(usage.usage());
        }
        observer.accept(chunk);
      });
    } catch (RuntimeException | Error failure) {
      operation.finish(isCancellation(failure) ? "cancelled" : "error", failureType(failure));
      throw failure;
    }

    try {
      subscriber.subscribeTo(llm.stream(request, cancellation));
    } catch (RuntimeException failure) {
      subscriber.onError(failure);
    } catch (Error fatal) {
      subscriber.onError(fatal);
      operation.finish("error", failureType(fatal));
      throw fatal;
    }

    return subscriber.result().whenComplete((result, failure) -> {
      if (failure != null) {
        operation.finish(isCancellation(failure) ? "cancelled" : "error", failureType(failure));
        return;
      }

      operation.usage(result.usage());
      operation.attribute("gen_ai.response.finish_reason", result.finish().kind());

      if (result.finish() instanceof FinishReason.Error error) {
        operation.finish("error", error.failure().code());
      } else if (result.finish() instanceof FinishReason.Aborted) {
        operation.finish("cancelled", null);
      } else {
        operation.finish("success", null);
      }
    });
  }

  /** 首个可展示输出：正文、思考或工具调用参数，不含用法与结束分片。 */
  private static boolean isOutput(StreamChunk chunk) {
    return chunk instanceof StreamChunk.TextDelta text && !text.text().isEmpty()
        || chunk instanceof StreamChunk.ReasoningDelta reasoning && !reasoning.text().isEmpty()
        || chunk instanceof StreamChunk.ToolCallDelta tool
            && (!tool.argumentsDelta().isEmpty()
                || tool.name() != null && !tool.name().isEmpty());
  }

  public static boolean isCancellation(Throwable failure) {
    return unwrap(failure) instanceof CancellationException;
  }

  /** 只返回异常类型名：消息里可能带请求地址或密钥片段。 */
  public static String failureType(Throwable failure) {
    return unwrap(failure).getClass().getSimpleName();
  }

  private static Throwable unwrap(Throwable failure) {
    Throwable current = failure;

    while ((current instanceof CompletionException || current instanceof ExecutionException)
        && current.getCause() != null) {
      current = current.getCause();
    }

    return current;
  }
}
