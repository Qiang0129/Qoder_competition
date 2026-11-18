package com.labelhub.agent.zfr.runtime.context;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.ILlmRuntimePort;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.FinishReason;
import com.labelhub.agent.zfr.runtime.llm.GenerateOptions;
import com.labelhub.agent.zfr.runtime.llm.LlmCallResult;
import com.labelhub.agent.zfr.runtime.llm.LlmStreamSubscriber;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

/**
 * 用一次独立模型调用生成上下文检查点。
 *
 * 与主循环共用模型运行时，但不传工具、不写会话日志：
 * 摘要是纯粹的文本任务，模型在摘要过程中没有任何写入或查询能力。
 * 输出上限单独配置，避免摘要本身再次挤爆上下文。
 */
public final class LlmContextSummarizer implements ContextSummarizer {

  /**
   * 摘要指令。要求覆盖标注助手真正需要的四类事实：
   * 关键规则、标注员纠正、未解决问题、已完成事实。
   */
  private static final String INSTRUCTION = """
      你现在是一次会话压缩任务，不是标注助手。请把上面的历史整理成一份检查点，
      让另一个模型读完后可以无缝继续处理当前标注问题。

      严格按以下 Markdown 小节输出，没有内容时写「无」：

      ## 任务目标与当前问题
      ## 关键规则与约束
      - 团队/个人规范、字段约束、判定口径；保留规范名和字段名原文。
      ## 标注员的纠正与显式指令
      - 标注员否定过什么、要求改用什么口径、明确的禁止项。
      ## 已完成的事实
      - 已读取的题目/字段/草稿结论；已提交的待确认建议或规范草稿。
      ## 未解决问题
      - 尚未核对的信息、冲突点、等待标注员决定的事项。
      ## 下一步
      - 一个与最新请求一致的动作。

      规则：
      - 只保留对继续回答有用的事实，不编造，不补充历史中没有的内容。
      - 保留字段名、规范名、枚举值、数值和错误码原文。
      - 区分「已确认」与「待确认」：字段建议和规范草稿只是待确认卡片，
        不能写成已写入草稿或已保存。
      - 如果历史中已有「【会话检查点】」，把它当作旧检查点，合并仍然有效的事实，
        删除已经过时的内容。
      - 只输出检查点正文，不要解释这次压缩，不要调用工具，不要继续回答标注员的问题。
      """;

  private final ILlmRuntimePort llm;
  private final String provider;
  private final String model;
  private final int maxTokens;
  private final String sessionId;

  public LlmContextSummarizer(
      ILlmRuntimePort llm,
      String provider,
      String model,
      int maxTokens,
      String sessionId
  ) {
    this.llm = Objects.requireNonNull(llm, "llm");
    this.provider = requireText(provider, "provider");
    this.model = requireText(model, "model");

    if (maxTokens <= 0) {
      throw new IllegalArgumentException("maxTokens must be positive");
    }

    this.maxTokens = maxTokens;
    this.sessionId = sessionId;
  }

  @Override
  public SummaryOutput summarize(SummarizationInput input, CancellationToken cancellation) {
    Objects.requireNonNull(input, "input");
    Objects.requireNonNull(cancellation, "cancellation");

    cancellation.throwIfCancelled();

    List<Message> messages = new ArrayList<>(2);
    messages.add(new Message.User(
        "compaction-input",
        List.of(new TextBlock(input.transcript())),
        new MessageSource.User()
    ));
    messages.add(new Message.User(
        "compaction-instruction",
        List.of(new TextBlock(INSTRUCTION)),
        new MessageSource.User()
    ));

    // 不传工具：摘要调用不应该产生工具调用，也不应该继承主链路的写入能力。
    GenerateOptions request = new GenerateOptions(
        provider,
        model,
        null,
        messages,
        List.of(),
        null,
        maxTokens,
        List.of(),
        sessionId
    );

    LlmStreamSubscriber subscriber = new LlmStreamSubscriber(cancellation);

    try {
      subscriber.subscribeTo(llm.stream(request, cancellation));
    } catch (RuntimeException failure) {
      // stream() 可能在返回 Publisher 前抛异常。
      subscriber.onError(failure);
    }

    LlmCallResult result;

    try {
      result = subscriber.result().toCompletableFuture().join();
    } catch (CompletionException failure) {
      Throwable cause = failure.getCause() == null ? failure : failure.getCause();

      if (cause instanceof CancellationException cancelled) {
        throw cancelled;
      }

      throw new IllegalStateException("summary call failed", cause);
    }

    cancellation.throwIfCancelled();

    FinishReason finish = result.finish();

    if (finish instanceof FinishReason.Error error) {
      throw new IllegalStateException(
          "summary failed [" + error.failure().code() + "]");
    }
    if (finish instanceof FinishReason.Aborted) {
      throw new CancellationException("summary aborted");
    }
    if (finish instanceof FinishReason.MaxTokens) {
      throw new IllegalStateException("summary reached the output token limit");
    }
    if (finish instanceof FinishReason.ToolCalls) {
      throw new IllegalStateException("summary unexpectedly requested tools");
    }

    StringBuilder text = new StringBuilder();

    for (ContentBlock block : result.content()) {
      if (block instanceof TextBlock line) {
        if (!text.isEmpty()) {
          text.append('\n');
        }
        text.append(line.text());
      }
    }

    String summary = text.toString().strip();

    if (summary.isEmpty()) {
      throw new IllegalStateException("summary is empty");
    }

    // 摘要调用也是真实计费：把模型与用量带回调用方，由它写成 model/usage 事件。
    return new SummaryOutput(summary, model, result.usage());
  }

  private static String requireText(String value, String name) {
    Objects.requireNonNull(value, name);

    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }

    return value.trim();
  }
}
