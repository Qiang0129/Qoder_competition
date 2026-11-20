package com.labelhub.agent.zfr.runtime.tool.output;

import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.IToolRuntimePort;
import com.labelhub.agent.zfr.runtime.context.TokenEstimator;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletionStage;
import java.util.stream.Collectors;

/**
 * 工具结果大小策略：超预算时先保存全文，再保留头尾预览与恢复地址。
 *
 * 作为运行层装饰器而不是循环内特判：这样所有工具（包括子 Agent 的工具）都
 * 走同一条出口，循环不需要知道存储细节。工具正文一旦超过给模型的预算，
 * 原样塞回上下文会让后续步骤不断挤占空间，因此这里把「完整正文」移到
 * 独立存储，只在消息里留下引用和少量预览。
 *
 * 三点约束：
 * 1. 只处理纯文本结果。带图片或结构化块的结果保持原样，避免破坏协议。
 * 2. 保存失败不回滚工具执行：记录告警后返回原结果，宁可超预算也不丢数据。
 * 3. 预览不是原始 JSON，提示里必须说清楚，防止模型把预览当成完整数据。
 */
public final class ToolResultSizePolicy implements IToolRuntimePort, AutoCloseable {

  /** 本预算策略不缩小读取结果，否则模型永远读不到超过一页的正文。 */
  public static final String READ_TOOL = "read_tool_result";

  /** 缩略提示的开头固定片段；运行层靠它判断一条结果是否已被缩略。 */
  public static final String TRUNCATION_MARKER = "[工具结果已缩略；";

  /** 与 {@link TokenEstimator} 保持一致的折算分母：中英文折中取 3 字符/token。 */
  private static final int CHARS_PER_TOKEN = 3;

  /** 估算器给每条消息预留的协议开销；预算里先扣掉，避免算在正文上。 */
  private static final int MESSAGE_OVERHEAD = 4;

  private static final String GAP = "\n\n[... 中间内容已省略，当前仅为头尾预览 ...]\n\n";

  private final IToolRuntimePort delegate;

  private final IToolOutputStore store;

  private final TokenEstimator estimator;

  private final int maxInlineTokens;

  public ToolResultSizePolicy(
      IToolRuntimePort delegate,
      IToolOutputStore store,
      TokenEstimator estimator,
      int maxInlineTokens
  ) {
    if (maxInlineTokens != 0 && (maxInlineTokens < 512 || maxInlineTokens > 65536)) {
      throw new IllegalArgumentException("tool result budget must be 0 or 512..65536");
    }

    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.store = Objects.requireNonNull(store, "store");
    this.estimator = Objects.requireNonNull(estimator, "estimator");
    this.maxInlineTokens = maxInlineTokens;
  }

  @Override
  public void close() throws Exception { if (delegate instanceof AutoCloseable resource) resource.close(); }

  @Override
  public List<ToolSchema> schemas(ToolExecutionContext context) {
    return delegate.schemas(context);
  }

  @Override
  public CompletionStage<ToolExecutionResult> execute(
      ToolCallBlock call,
      ToolExecutionContext context,
      CancellationToken cancellation
  ) {
    return delegate.execute(call, context, cancellation)
        .thenApply(result -> retain(call, context, result));
  }

  @Override
  public com.labelhub.agent.zfr.runtime.tool.ToolCallPlan plan(ToolCallBlock call, ToolExecutionContext context, CancellationToken cancellation) {
    var original = delegate.plan(call, context, cancellation);
    return new com.labelhub.agent.zfr.runtime.tool.ToolCallPlan(original.concurrent(), () -> original.prepare().get().thenApply(prepared ->
        new com.labelhub.agent.zfr.runtime.tool.ToolCallPlan.Prepared() {
          public CompletionStage<ToolExecutionResult> dispatch() { return prepared.dispatch(); }
          public CompletionStage<ToolExecutionResult> complete(ToolExecutionResult result) {
            return prepared.complete(result).thenApply(settled -> retain(call, context, settled));
          }
        }));
  }

  /** 超预算时改写结果；任何判断都不成立时原样返回。 */
  private ToolExecutionResult retain(
      ToolCallBlock call,
      ToolExecutionContext context,
      ToolExecutionResult result
  ) {
    if (maxInlineTokens == 0
        || READ_TOOL.equals(call.name())
        || result.content().stream().anyMatch(block -> !(block instanceof TextBlock))
        || estimator.estimateContent(result.content()) <= maxInlineTokens) {
      return result;
    }

    // 相邻文本按原顺序拼接；不改写成 JSON，也不冒充完整的结构化结果。
    String text = result.content().stream()
        .map(block -> ((TextBlock) block).text())
        .collect(Collectors.joining());
    String errorPrefix = result.isError() ? result.errorCode() + ": " : "";

    IToolOutputStore.Reference reference;

    try {
      reference = store.saveText(context.sessionId(), call.name(), call.id(), text);
    } catch (RuntimeException failure) {
      com.labelhub.agent.zfr.infrastructure.tool.FileToolOutputStore.warnSaveFailure(
          call.name(), call.id(), failure);
      return result;
    }

    // 以全部字节数预留提示长度：实际省略量不会比它更长。
    String worstNotice = notice(reference, reference.bytes());
    long maxUnits = (long) (maxInlineTokens - MESSAGE_OVERHEAD) * CHARS_PER_TOKEN;
    long available = maxUnits - errorPrefix.length() - GAP.length() - worstNotice.length();

    if (available <= 0) {
      // 预算连提示都放不下：保留原结果，至少不丢数据。
      return result;
    }

    int headUnits = (int) Math.min(text.length(), (available + 1) / 2);
    String head = head(text, headUnits);
    int tailUnits = (int) Math.min(available / 2, text.length() - head.length());
    String tail = tail(text, tailUnits);
    long omitted = reference.bytes() - utf8Bytes(head) - utf8Bytes(tail);

    String summary = errorPrefix
        + head
        + (omitted > 0 ? GAP : "")
        + tail
        + notice(reference, Math.max(0L, omitted));

    List<ContentBlock> content = List.of(new TextBlock(summary));

    return new ToolExecutionResult(
        content,
        result.isError(),
        result.errorCode(),
        result.additionalContexts(),
        result.concludesTurn()
    );
  }

  /**
   * 恢复提示：模型需要知道「有全文、怎么分页、预览不可信」三件事，
   * 否则容易把预览当完整数据，或为了拿全文重复执行原工具。
   */
  private static String notice(IToolOutputStore.Reference reference, long omittedBytes) {
    return "\n\n" + TRUNCATION_MARKER + "省略 " + omittedBytes + " UTF-8 字节。完整正文已保存：tool-output:"
        + reference.outputId() + "；总计 " + reference.characters() + " 个 Unicode 码点。"
        + "需要原文时调用 " + READ_TOOL + "，outputId=\"" + reference.outputId()
        + "\"，offset=0；按 nextOffset 分页读取。"
        + "预览可能不是有效 JSON，不能当作完整数据，也不要为了取全文重复执行原工具。]";
  }

  private static long utf8Bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8).length;
  }

  /** 头部截断不能把代理对切开，否则会生成非法字符串。 */
  private static String head(String text, int units) {
    int end = Math.min(text.length(), units);

    if (end > 0 && end < text.length()
        && Character.isHighSurrogate(text.charAt(end - 1))
        && Character.isLowSurrogate(text.charAt(end))) {
      end--;
    }

    return text.substring(0, end);
  }

  private static String tail(String text, int units) {
    int start = Math.max(0, text.length() - units);

    if (start > 0 && start < text.length()
        && Character.isHighSurrogate(text.charAt(start - 1))
        && Character.isLowSurrogate(text.charAt(start))) {
      start++;
    }

    return text.substring(start);
  }
}
