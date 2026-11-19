package com.labelhub.agent.zfr.runtime;

import com.labelhub.agent.zfr.runtime.context.CompactionOutcome;
import com.labelhub.agent.zfr.runtime.context.ContextCompactor;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.FinishReason;
import com.labelhub.agent.zfr.runtime.llm.GenerateOptions;
import com.labelhub.agent.zfr.runtime.llm.LlmCallResult;
import com.labelhub.agent.zfr.runtime.llm.LlmFailure;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.TokenUsage;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.llm.ToolSchema;
import com.labelhub.agent.zfr.runtime.session.SessionEvent;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionInbox;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.runtime.session.TurnEndReason;
import com.labelhub.agent.zfr.runtime.telemetry.IRuntimeTelemetry;
import com.labelhub.agent.zfr.runtime.telemetry.SafeRuntimeTelemetry;
import com.labelhub.agent.zfr.runtime.telemetry.TelemetryLlmCall;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import com.labelhub.agent.zfr.runtime.tool.output.ToolResultSizePolicy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * 驱动一个会话中的模型调用和工具执行。
 *
 * 从会话日志构造模型请求，串行执行工具，并驱动多步骤循环。
 * 一个会话日志应只由一个 Loop 实例驱动。
 *
 * 结构对齐参考实现：
 * runTurn → runSteps → buildRequest / callModel（含请求前压缩与超限恢复）/ executeToolCalls。
 */
public final class ReactLoopAgent {

  private static final System.Logger LOG =
      System.getLogger(ReactLoopAgent.class.getName());

  /** 当前 Agent 的身份。 */
  private final String agentId;

  /** 当前会话所属用户。 */
  private final String userId;

  /** 当前 Loop 的配置。 */
  private final ReactLoopOptions options;

  /** 当前会话的事件日志。 */
  private final SessionLog session;

  /** 模型运行接口。 */
  private final ILlmRuntimePort llm;

  /** 工具运行接口。 */
  private final IToolRuntimePort tools;

  /** 为 null 表示关闭自动压缩。 */
  private final ContextCompactor compaction;

  /** 为 null 表示不接受运行中补充指令。 */
  private final SessionInbox inbox;

  /** 观察端口；关闭采集时是无操作实现。 */
  private final IRuntimeTelemetry telemetry;

  /** 当前是否有一轮任务正在执行。 */
  private boolean running;

  /** 本轮是否还能接收补充指令；收尾后置 false。 */
  private boolean acceptingInput;

  /** 已分配的最大轮次编号，第一轮从 1 开始。 */
  private long turnCount;

  public ReactLoopAgent(
      String agentId,
      String userId,
      ReactLoopOptions options,
      SessionLog session,
      ILlmRuntimePort llm,
      IToolRuntimePort tools
  ) {
    this(agentId, userId, options, session, llm, tools, null);
  }

  /** 可选接入请求前压缩，旧构造方式保持关闭。 */
  public ReactLoopAgent(
      String agentId,
      String userId,
      ReactLoopOptions options,
      SessionLog session,
      ILlmRuntimePort llm,
      IToolRuntimePort tools,
      ContextCompactor compaction
  ) {
    this(agentId, userId, options, session, llm, tools, compaction, null, null);
  }

  /**
   * 完整构造：可接入补充指令信箱与运行观察。
   *
   * @param inbox     为 null 时本轮不接受补充指令
   * @param telemetry 为 null 或 NOOP 时不做任何采集
   */
  public ReactLoopAgent(
      String agentId,
      String userId,
      ReactLoopOptions options,
      SessionLog session,
      ILlmRuntimePort llm,
      IToolRuntimePort tools,
      ContextCompactor compaction,
      SessionInbox inbox,
      IRuntimeTelemetry telemetry
  ) {
    requireText(agentId, "agentId");
    requireText(userId, "userId");

    this.agentId = agentId;
    this.userId = userId;
    this.options = Objects.requireNonNull(options, "options");
    this.session = Objects.requireNonNull(session, "session");
    this.llm = Objects.requireNonNull(llm, "llm");
    this.tools = Objects.requireNonNull(tools, "tools");
    this.compaction = compaction;
    this.inbox = inbox;
    this.telemetry = SafeRuntimeTelemetry.wrap(
        telemetry == null ? IRuntimeTelemetry.NOOP : telemetry);

    // 仅恢复编号，不代表已经实现未结束轮次的中断恢复。
    for (SessionEvent event : session.events()) {
      if (event.data() instanceof SessionEventData.TurnStart start) {
        turnCount = Math.max(turnCount, start.turn());
      }
    }
  }

  /**
   * 执行一轮任务，包含一次或多次模型请求及工具执行。
   *
   * 当前方法会阻塞等待任务结束。
   * 返回结束原因；助手内容保存在会话日志中。
   */
  public TurnEndReason runTurn(Message.User input, CancellationToken cancellation) {
    return runTurn(input, cancellation, ReactLoopListener.NONE);
  }

  /** 实时通知只属于本轮，不会串入其他会话或摘要请求。 */
  public TurnEndReason runTurn(
      Message.User input,
      CancellationToken cancellation,
      ReactLoopListener listener
  ) {
    Objects.requireNonNull(input, "input");
    Objects.requireNonNull(cancellation, "cancellation");
    Objects.requireNonNull(listener, "listener");

    // 已取消的请求不启动新轮次。
    cancellation.throwIfCancelled();

    // 如果本次启动被拒绝，不能关闭已有轮次，因此放在 try 外面。
    long turn = beginTurn(input);
    IRuntimeTelemetry.Operation turnTrace = telemetry.start(
        IRuntimeTelemetry.Kind.TURN,
        IRuntimeTelemetry.NONE,
        Map.of(
            "session.id", session.sessionId(),
            "agent.id", agentId,
            "labelhub.turn", turn
        ));

    TurnEndReason reason = new TurnEndReason.Error(
        "TURN_INCOMPLETE",
        "Turn did not complete"
    );
    try {
      listener.onUser(turn, input);
      reason = runSteps(turn, cancellation, listener, turnTrace);

    } catch (RuntimeException failure) {
      Throwable cause = failure;

      // join() 可能把真正的异常包装在 CompletionException 中。
      while (cause instanceof CompletionException && cause.getCause() != null) {
        cause = cause.getCause();
      }

      if (cause instanceof CancellationException) {
        reason = new TurnEndReason.Aborted(
            TurnEndReason.CancelCause.PARENT,
            "Turn was cancelled by the caller"
        );
      } else {
        String message = cause.getMessage();

        reason = new TurnEndReason.Error(
            "LOOP_ERROR",
            message != null ? message : cause.getClass().getSimpleName()
        );
      }

    } finally {
      try {
        endTurn(turn, reason);
      } catch (RuntimeException | Error failure) {
        turnTrace.finish("error", TelemetryLlmCall.failureType(failure));
        throw failure;
      } finally {
        if (reason instanceof TurnEndReason.Aborted) {
          turnTrace.finish("cancelled", null);
        } else if (reason instanceof TurnEndReason.Error error) {
          turnTrace.finish("error", error.code());
        } else {
          turnTrace.finish("success", null);
        }
      }
    }

    return reason;
  }

  /** 执行本轮任务中的多个步骤。 */
  private TurnEndReason runSteps(
      long turn,
      CancellationToken cancellation,
      ReactLoopListener listener,
      IRuntimeTelemetry.Operation turnTrace
  ) {
    for (long step = 1; step <= options.maxSteps(); step++) {
      cancellation.throwIfCancelled();

      // 只在完整工具组结束后的下一步入口领取，不插入尚未配对的调用与结果之间。
      for (Message.User message : claimInput(cancellation)) {
        listener.onUser(turn, message);
      }

      session.append(new SessionEventData.StepStart(turn, step));
      IRuntimeTelemetry.Operation stepTrace = telemetry.start(
          IRuntimeTelemetry.Kind.STEP,
          turnTrace,
          Map.of("labelhub.turn", turn, "labelhub.step", step));

      try {
        // 1. 根据当前日志请求模型。
        LlmCallResult result = callModel(turn, step, cancellation, listener, stepTrace);

        // 2. 提取本次模型提出的工具调用。
        List<ToolCallBlock> calls = new ArrayList<>();
        for (ContentBlock block : result.content()) {
          if (block instanceof ToolCallBlock call) {
            calls.add(call);
          }
        }

        // 同一步骤中的调用 ID 必须唯一，否则结果无法明确关联。
        Set<String> callIds = new HashSet<>();
        for (ToolCallBlock call : calls) {
          if (!callIds.add(call.id())) {
            throw new IllegalStateException("Duplicate tool call ID: " + call.id());
          }
        }

        // 3. 记录完整助手消息，包括其中的工具调用。
        Message.Assistant assistant = new Message.Assistant(
            UUID.randomUUID().toString(),
            result.content(),
            new MessageSource.Model(options.provider(), options.model())
        );

        boolean interrupted = result.finish() instanceof FinishReason.Aborted
            || result.finish() instanceof FinishReason.Error;

        session.append(new SessionEventData.AssistantMessage(
            turn, step, assistant, interrupted
        ));
        listener.onAssistant(turn, step, assistant);

        // 4. 订阅者在取消、错误、输出上限时不保留可执行工具调用。
        if (result.finish() instanceof FinishReason.Aborted
            || result.finish() instanceof FinishReason.Error
            || result.finish() instanceof FinishReason.MaxTokens) {
          return resolveTurnEndReason(result.finish());
        }

        // 5. 没有工具调用时结束；虚报工具调用的情况转换为错误。
        if (calls.isEmpty()) {
          // 模型已经给出最终回答，但本轮期间又收到了补充指令：
          // 不丢掉这些输入，继续下一步让模型看到新消息。
          if (result.finish() instanceof FinishReason.Stop && continueForInput()) {
            continue;
          }
          return resolveTurnEndReason(result.finish());
        }

        // 6. 执行本步骤的工具，将每次调用的结果写入日志。
        boolean concludesTurn = executeToolCalls(
            calls, turn, step, cancellation, listener, stepTrace
        );

        // 已提交的结果保留；取消后不再请求下一步模型。
        cancellation.throwIfCancelled();

        // 7. 工具明确要求结束本轮，不再调用模型。
        if (concludesTurn) {
          if (continueForInput()) {
            continue;
          }
          return new TurnEndReason.Completed();
        }

        // 下一步构造请求时，会从日志中读到本步工具结果。
      } finally {
        try {
          session.append(new SessionEventData.StepEnd(turn, step));
        } finally {
          stepTrace.finish("success", null);
        }
      }
    }

    return new TurnEndReason.Error(
        "MAX_STEPS_REACHED",
        "Maximum step count reached: " + options.maxSteps()
    );
  }

  /** 领取补充指令；取消时不再写入新消息。 */
  private synchronized List<Message.User> claimInput(CancellationToken cancellation) {
    cancellation.throwIfCancelled();

    return inbox == null ? List.of() : inbox.claim();
  }

  /**
   * 与追加入口共用锁：避免「刚判定收尾、又收下一条没人处理的消息」。
   *
   * 有新消息时继续下一步；否则关闭接收门，之后到达的消息会被入口拒绝。
   */
  private synchronized boolean continueForInput() {
    if (inbox != null && inbox.hasPending()) {
      return true;
    }

    acceptingInput = false;
    return false;
  }

  /** 根据当前日志、Loop 配置和可用工具，构造一次模型请求。 */
  private GenerateOptions buildRequest(List<ToolSchema> schemas) {
    return new GenerateOptions(
        options.provider(),
        options.model(),
        options.reasoningEffort(),
        session.deriveMessages(),
        schemas,
        options.temperature(),
        options.maxTokens(),
        options.stop(),
        session.sessionId()
    );
  }

  /** 执行一次模型调用，等待流式结果收集完成。 */
  private LlmCallResult callModel(
      long turn,
      long step,
      CancellationToken cancellation,
      ReactLoopListener listener,
      IRuntimeTelemetry.Operation stepTrace
  ) {
    cancellation.throwIfCancelled();

    ToolExecutionContext context = new ToolExecutionContext(
        agentId, userId, session.sessionId(), turn, step
    );
    List<ToolSchema> schemas = List.copyOf(tools.schemas(context));

    compactBeforeRequest(schemas, cancellation, stepTrace);

    for (int attempt = 1; attempt <= 2; attempt++) {
      cancellation.throwIfCancelled();
      session.assertWritable();
      // 恢复后重新派生可见历史；只重发模型请求，不重启步骤或重执行工具。
      LlmCallResult result = TelemetryLlmCall.collect(
          llm,
          buildRequest(schemas),
          cancellation,
          chunk -> listener.onChunk(turn, step, chunk),
          telemetry,
          stepTrace,
          "chat",
          attempt
      ).toCompletableFuture().join();

      // 每次请求都单独记录用量：重试也是一次真实计费，不能被后一次覆盖。
      recordUsage(turn, step, result.usage());

      // 交给 runSteps 记录取消前的部分输出，不能在这里直接丢掉。
      if (result.finish() instanceof FinishReason.Aborted) {
        return result;
      }
      cancellation.throwIfCancelled();
      if (!(result.finish() instanceof FinishReason.Error error)) {
        return result;
      }

      session.append(new SessionEventData.ModelRequestError(
          turn, step, attempt, error.failure()
      ));

      if (attempt == 2 || compaction == null || !result.content().isEmpty()
          || !LlmFailure.CONTEXT_WINDOW_EXCEEDED.equals(error.failure().code())) {
        return result;
      }

      IRuntimeTelemetry.Operation compactionOperation = null;

      try {
        compactionOperation = telemetry.start(
            IRuntimeTelemetry.Kind.COMPACTION,
            stepTrace,
            Map.of("labelhub.compaction.mode", "overflow-recovery"));

        CompactionOutcome recovery = compaction.recoverOverflow(session, schemas, cancellation);
        cancellation.throwIfCancelled();
        session.append(new SessionEventData.ContextCompaction(
            turn,
            step,
            recovery.beforeTokens(),
            recovery.afterTokens(),
            recovery.droppedEvents(),
            recovery.canRetry()
        ));

        compactionOperation.attribute("labelhub.context.tokens_before", recovery.beforeTokens());
        compactionOperation.attribute("labelhub.context.tokens_after", recovery.afterTokens());
        compactionOperation.finish(recovery.canRetry() ? "compacted" : "skipped", null);

        if (!recovery.canRetry()) {
          return result;
        }
      } catch (RuntimeException failure) {
        if (compactionOperation != null) {
          compactionOperation.finish(
              cancellation.isCancelled() || TelemetryLlmCall.isCancellation(failure)
                  ? "cancelled"
                  : "error",
              TelemetryLlmCall.failureType(failure));
        }

        cancellation.throwIfCancelled();
        session.assertWritable();
        Throwable cause = failure;

        while (cause instanceof CompletionException && cause.getCause() != null) {
          cause = cause.getCause();
        }

        if (cause instanceof CancellationException cancelled) {
          throw cancelled;
        }

        LOG.log(System.Logger.Level.WARNING,
            "Context overflow recovery failed; preserving the model request error");
        return result;
      }
    }

    throw new IllegalStateException("Model request attempt limit exceeded");
  }

  /** 用量只是审计事实：没带回 usage（网关不支持或未开启）就不写，不补零。 */
  private void recordUsage(long turn, long step, TokenUsage usage) {
    if (usage == null) {
      return;
    }

    session.append(new SessionEventData.ModelUsage(
        turn, step, "chat", options.model(), usage));
  }

  /**
   * 与原版自动 pre-step 策略一致：普通压缩失败警告后继续，取消则中止。
   */
  private void compactBeforeRequest(
      List<ToolSchema> schemas,
      CancellationToken cancellation,
      IRuntimeTelemetry.Operation parent
  ) {
    if (compaction == null) {
      return;
    }

    IRuntimeTelemetry.Operation operation = telemetry.start(
        IRuntimeTelemetry.Kind.COMPACTION,
        parent,
        Map.of("labelhub.compaction.mode", "automatic"));

    try {
      CompactionOutcome outcome = compaction.compactIfNeeded(session, schemas, cancellation);

      if (outcome == null) {
        operation.finish("skipped", null);
      } else {
        operation.attribute("labelhub.context.tokens_before", outcome.beforeTokens());
        operation.attribute("labelhub.context.tokens_after", outcome.afterTokens());
        operation.finish(outcome.canRetry() ? "compacted" : "skipped", null);
      }
    } catch (RuntimeException failure) {
      operation.finish(
          cancellation.isCancelled() || TelemetryLlmCall.isCancellation(failure)
              ? "cancelled"
              : "error",
          TelemetryLlmCall.failureType(failure));

      cancellation.throwIfCancelled();
      session.assertWritable();
      Throwable cause = failure;

      while (cause instanceof CompletionException && cause.getCause() != null) {
        cause = cause.getCause();
      }

      if (cause instanceof CancellationException cancelled) {
        throw cancelled;
      }

      // 不输出原始错误或请求，避免在警告中泄漏模型服务认证信息。
      LOG.log(
          System.Logger.Level.WARNING,
          "Automatic context compaction failed; continuing the model request"
      );
    }
  }

  /**
   * 按模型给出的顺序，串行执行本步骤的工具调用。
   * 调用前，助手消息应已写入日志。
   *
   * @return 是否有工具要求结束本轮任务
   */
  private boolean executeToolCalls(
      List<ToolCallBlock> calls,
      long turn,
      long step,
      CancellationToken cancellation,
      ReactLoopListener listener,
      IRuntimeTelemetry.Operation parent
  ) {
    calls = List.copyOf(Objects.requireNonNull(calls, "calls"));
    Objects.requireNonNull(cancellation, "cancellation");

    boolean concludesTurn = false;

    // 工具提供的附加上下文，在全部工具结果之后追加。
    List<Message.User> additionalContexts = new ArrayList<>();

    // 一旦出现无法正常取得结果的异常，不再启动后续工具。
    RuntimeException dispatchFailure = null;

    for (ToolCallBlock call : calls) {
      session.append(new SessionEventData.ToolCall(turn, step, call));
      IRuntimeTelemetry.Operation operation = telemetry.start(
          IRuntimeTelemetry.Kind.TOOL,
          parent,
          Map.of("tool.name", call.name(), "tool.call.id", call.id()));

      ToolExecutionResult result;

      if (dispatchFailure != null) {
        result = ToolExecutionResult.failure(
            "TOOL_NOT_DISPATCHED",
            "TOOL_NOT_DISPATCHED: Skipped because an earlier "
                + "tool execution could not be settled normally"
        );

      } else if (cancellation.isCancelled()) {
        result = ToolExecutionResult.failure(
            "TOOL_ABORTED_BEFORE_DISPATCH",
            "TOOL_ABORTED_BEFORE_DISPATCH: Cancelled before this tool was dispatched"
        );

      } else {
        try {
          listener.onToolStarted(turn, step, call);
          result = executeTool(call, turn, step, cancellation);
        } catch (RuntimeException failure) {
          dispatchFailure = failure;

          // 异常不一定意味着工具没有执行，保守记录结果未知，不自动重试。
          result = ToolExecutionResult.failure(
              "TOOL_OUTCOME_UNKNOWN",
              "TOOL_OUTCOME_UNKNOWN: Execution could not be confirmed. "
                  + "The tool may have produced side effects. Do not automatically retry"
          );
        }
      }

      try {
        Message.ToolResult message = toToolResultMessage(call, result);

        session.append(new SessionEventData.ToolResult(turn, step, message));
        listener.onToolResult(turn, step, call, result);
        finishToolTrace(operation, result);
      } catch (RuntimeException | Error failure) {
        operation.finish("error", TelemetryLlmCall.failureType(failure));
        throw failure;
      }

      additionalContexts.addAll(result.additionalContexts());
      concludesTurn = concludesTurn || result.concludesTurn();
    }

    // 不把用户角色的上下文插在一组工具结果中间。
    for (Message.User context : additionalContexts) {
      session.append(new SessionEventData.UserMessage(context));
    }

    if (dispatchFailure != null) {
      throw new IllegalStateException(
          "Tool dispatch failed; an outcome may be unknown. Do not automatically retry",
          dispatchFailure
      );
    }

    return concludesTurn;
  }

  /** 工具结果只记录篇幅与是否缩略，不记录正文。 */
  private static void finishToolTrace(
      IRuntimeTelemetry.Operation operation,
      ToolExecutionResult result
  ) {
    long characters = 0;
    boolean truncated = false;

    for (ContentBlock block : result.content()) {
      if (block instanceof TextBlock text) {
        characters += text.text().length();
        truncated = truncated || text.text().contains(ToolResultSizePolicy.TRUNCATION_MARKER);
      }
    }

    operation.attribute("labelhub.tool.result.chars", characters);
    operation.attribute("labelhub.tool.result.truncated", truncated);

    String code = result.errorCode();
    String outcome = !result.isError() ? "success"
        : code != null && (code.contains("ABORT") || code.contains("CANCEL")) ? "cancelled"
        : "TOOL_NOT_DISPATCHED".equals(code) ? "skipped" : "error";

    operation.finish(outcome, code);
  }

  /** 执行模型提出的一次工具调用。 */
  private ToolExecutionResult executeTool(
      ToolCallBlock call,
      long turn,
      long step,
      CancellationToken cancellation
  ) {
    Objects.requireNonNull(call, "call");
    Objects.requireNonNull(cancellation, "cancellation");

    // 已取消时，不再启动新的工具调用。
    cancellation.throwIfCancelled();

    // 身份和会话信息来自后端，而不是模型生成的参数。
    ToolExecutionContext context = new ToolExecutionContext(
        agentId, userId, session.sessionId(), turn, step
    );

    CompletionStage<ToolExecutionResult> execution = Objects.requireNonNull(
        tools.execute(call, context, cancellation),
        "tools.execute returned null"
    );

    return Objects.requireNonNull(
        execution.toCompletableFuture().join(),
        "Tool execution result must not be null"
    );
  }

  /** 将工具运行结果转换为可以加入模型历史的工具消息。 */
  private Message.ToolResult toToolResultMessage(
      ToolCallBlock call,
      ToolExecutionResult result
  ) {
    Objects.requireNonNull(call, "call");
    Objects.requireNonNull(result, "result");

    return new Message.ToolResult(
        UUID.randomUUID().toString(),
        result.content(),
        new MessageSource.Tool(call.name()),
        call.id(),
        result.isError()
    );
  }

  /** 将模型生成的结束原因，转换为本轮任务的结束原因。 */
  private TurnEndReason resolveTurnEndReason(FinishReason finish) {
    if (finish instanceof FinishReason.Stop) {
      return new TurnEndReason.Completed();
    }

    if (finish instanceof FinishReason.MaxTokens) {
      return new TurnEndReason.MaxTokens();
    }

    if (finish instanceof FinishReason.Aborted aborted) {
      return new TurnEndReason.Aborted(
          TurnEndReason.CancelCause.PARENT,
          aborted.failure().message()
      );
    }

    if (finish instanceof FinishReason.Error error) {
      return new TurnEndReason.Error(
          error.failure().code(),
          error.failure().message()
      );
    }

    return new TurnEndReason.Error(
        "EMPTY_TOOL_CALLS",
        "Model reported tool calls but returned no tool call blocks"
    );
  }

  /** 开始一轮任务，返回本轮编号。 */
  private synchronized long beginTurn(Message.User input) {
    Objects.requireNonNull(input, "input");

    if (running) {
      throw new IllegalStateException("This Loop already has a running turn");
    }

    long turn = Math.incrementExact(turnCount);

    session.append(new SessionEventData.TurnStart(turn));
    session.append(new SessionEventData.UserMessage(input));

    turnCount = turn;
    running = true;
    acceptingInput = inbox != null;

    return turn;
  }

  /**
   * 运行中追加一条补充指令。
   *
   * 入口层（HTTP）调用：只负责排队，真正的领取发生在下一个步骤边界。
   * 本轮已进入收尾或未运行时直接拒绝，避免收下一条没人处理的消息。
   */
  public synchronized void steer(Message.User input) {
    Objects.requireNonNull(input, "input");

    if (inbox == null) {
      throw new IllegalStateException("当前会话不支持运行中补充指令");
    }
    if (!running || !acceptingInput) {
      throw new IllegalStateException("本轮已进入收尾，请作为新消息发送");
    }

    inbox.append(input);
  }

  /** 当前是否还能接收补充指令；供入口层区分 409 与 404。 */
  public synchronized boolean acceptsSteering() {
    return running && acceptingInput && inbox != null;
  }

  /** 记录一轮任务的结束，并释放运行状态。 */
  private synchronized void endTurn(long turn, TurnEndReason reason) {
    Objects.requireNonNull(reason, "reason");

    if (!running || turn != turnCount) {
      throw new IllegalStateException("Cannot end a turn that is not currently running");
    }

    // 先关闭接收门并结算未领取消息，再写 turn/end：
    // 顺序反过来的话，前端可能先看到本轮已结束、再看到一条永远不会执行的补充指令。
    acceptingInput = false;

    if (inbox != null) {
      inbox.close();
    }

    session.append(new SessionEventData.TurnEnd(turn, reason));

    running = false;
  }

  private static void requireText(String value, String name) {
    Objects.requireNonNull(value, name);

    if (value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }
}
