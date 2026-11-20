package com.labelhub.agent.zfr.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.context.AssistantContextRefresh;
import com.labelhub.agent.zfr.assistant.context.SkillContextRefresh;
import com.labelhub.agent.zfr.assistant.subagent.CompletedTurnSeed;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.context.ModelContextRegistry;
import com.labelhub.agent.zfr.runtime.context.ModelContextContributor;
import com.labelhub.agent.zfr.runtime.tool.RefreshingToolRuntime;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.api.AssistantAnswerRequest;
import com.labelhub.agent.zfr.assistant.api.AssistantSteerRequest;
import com.labelhub.agent.zfr.assistant.history.AssistantHistoryClient;
import com.labelhub.agent.zfr.assistant.interaction.AssistantInteractionRegistry;
import com.labelhub.agent.zfr.assistant.interaction.AssistantQuestion;
import com.labelhub.agent.zfr.assistant.interaction.AssistantUiBridge;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.model.AssistantChatRequest;
import com.labelhub.agent.zfr.assistant.model.ModelRuntimeConfig;
import com.labelhub.agent.zfr.assistant.patch.AssistantPatchBridge;
import com.labelhub.agent.zfr.assistant.patch.AssistantPatchProposal;
import com.labelhub.agent.zfr.assistant.permission.AssistantPermissionPolicy;
import com.labelhub.agent.zfr.assistant.permission.AssistantToolScope;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillBridge;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog.LoadedSkill;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillProposal;
import com.labelhub.agent.zfr.assistant.steer.AssistantSteerRegistry;
import com.labelhub.agent.zfr.assistant.steer.AssistantSteerRegistry.SteerOutcome;
import com.labelhub.agent.zfr.assistant.subagent.AssistantSubagentService;
import com.labelhub.agent.zfr.assistant.subagent.SubagentBudget;
import com.labelhub.agent.zfr.assistant.tool.AssistantTools;
import com.labelhub.agent.zfr.assistant.tool.DelegateReviewTool;
import com.labelhub.agent.zfr.assistant.validation.AssistantAnswerValidator;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.infrastructure.backend.BackendModelConfigClient;
import com.labelhub.agent.zfr.infrastructure.llm.ChatCompletionsEndpoint;
import com.labelhub.agent.zfr.infrastructure.llm.ChatCompletionsRuntimeFactory;
import com.labelhub.agent.zfr.runtime.CancellationSource;
import com.labelhub.agent.zfr.runtime.ILlmRuntimePort;
import com.labelhub.agent.zfr.runtime.IToolRuntimePort;
import com.labelhub.agent.zfr.runtime.ReactLoopAgent;
import com.labelhub.agent.zfr.runtime.ReactLoopListener;
import com.labelhub.agent.zfr.runtime.ReactLoopOptions;
import com.labelhub.agent.zfr.runtime.context.ContextCompactor;
import com.labelhub.agent.zfr.runtime.context.TokenEstimator;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.TokenUsageTotals;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.session.ISessionLogStore;
import com.labelhub.agent.zfr.runtime.session.InterruptedSessionRecovery;
import com.labelhub.agent.zfr.runtime.session.SessionEvent;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionInbox;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.runtime.session.SessionMetadata;
import com.labelhub.agent.zfr.runtime.session.SessionState;
import com.labelhub.agent.zfr.runtime.session.SessionStoreFailures;
import com.labelhub.agent.zfr.runtime.session.SessionTokenUsage;
import com.labelhub.agent.zfr.runtime.session.TurnEndReason;
import com.labelhub.agent.zfr.runtime.telemetry.IRuntimeTelemetry;
import com.labelhub.agent.zfr.runtime.tool.RuntimeTool;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionResult;
import com.labelhub.agent.zfr.runtime.tool.output.IToolOutputStore;
import com.labelhub.agent.zfr.runtime.tool.output.ReadToolResultTool;
import com.labelhub.agent.zfr.runtime.tool.output.ToolResultSizePolicy;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * AI 标注助手的 ReAct 版实现。
 *
 * 一轮请求 = 在标注员会话上追加一次 runTurn：会话跨作业共享，每轮先补一条
 * 当前作业上下文，模型再通过工具读取作业快照，最终回答以 SSE delta 实时返回。
 * 旧实现（backend 的 LabelerAssistantService）保持不变，由 backend 的开关决定走哪条链路。
 */
@Service
public class LabelerAssistantReActService {

  private static final System.Logger LOG =
      System.getLogger(LabelerAssistantReActService.class.getName());

  private static final int MAX_QUESTION_LENGTH = 500;
  private static final int MAX_HISTORY_ITEMS = 8;
  private static final int MAX_HISTORY_CONTENT_LENGTH = 1000;
  private static final String PROMPT_FILE = "labeler-assistant-system.md";
  private static final String PROVIDER = "chat-completions";

  /** 工具参数与结果的预览上限：前端只展示摘要，完整内容仍在事件日志里。 */
  private static final int TOOL_ARGUMENT_PREVIEW = 400;
  private static final int TOOL_RESULT_PREVIEW = 500;

  /** 补充指令在 SSE 里的正文预览上限；完整正文已在会话事件中。 */
  private static final int INBOX_PREVIEW = 200;

  /** 只用 /规范名 触发时需要补的默认诉求。 */
  private static final String DEFAULT_SKILL_QUESTION =
      "请先按这条规范说明判定标准，再针对我当前的作业给出建议。";

  private final ObjectMapper objectMapper;
  private final AgentZfrProperties properties;
  private final ChatCompletionsRuntimeFactory runtimeFactory;
  private final com.labelhub.agent.zfr.config.RuntimeServicePlugins runtimeServices;
  private final BackendModelConfigClient modelConfigClient;
  private final PromptTemplateLoader promptTemplateLoader;
  private final AssistantAnswerValidator answerValidator;
  private final AssistantSkillCatalog skillCatalog;
  private final AssistantInteractionRegistry interactions;
  private final AssistantHistoryClient historyClient;
  private final AssistantSubagentService subagentService;
  private final com.labelhub.agent.zfr.assistant.subagent.ManagedSubagentTasks managedTasks;
  private final AssistantSteerRegistry steers;
  private final AssistantContextRefresh contextRefresh;
  private final IRuntimeTelemetry telemetry;

  /** 未配置会话存储时为 null，此时每轮新建内存日志。 */
  private final ISessionLogStore sessionLogStore;

  /** 工具正文存储；未开启时为空，长结果保持原样且不注册 read_tool_result。 */
  private final IToolOutputStore toolOutputStore;

  public LabelerAssistantReActService(
      ObjectMapper objectMapper,
      AgentZfrProperties properties,
      com.labelhub.agent.zfr.config.RuntimeServicePlugins runtimeServices,
      BackendModelConfigClient modelConfigClient,
      PromptTemplateLoader promptTemplateLoader,
      AssistantAnswerValidator answerValidator,
      AssistantSkillCatalog skillCatalog,
      AssistantInteractionRegistry interactions,
      AssistantHistoryClient historyClient,
      AssistantSubagentService subagentService,
      com.labelhub.agent.zfr.assistant.subagent.ManagedSubagentTasks managedTasks,
      ObjectProvider<ISessionLogStore> sessionLogStores,
      AssistantSteerRegistry steers,
      AssistantContextRefresh contextRefresh,
      ObjectProvider<IToolOutputStore> toolOutputStores
  ) {
    this.objectMapper = objectMapper;
    this.properties = properties;
    this.runtimeServices = runtimeServices;
    this.runtimeFactory = runtimeServices.models();
    this.modelConfigClient = modelConfigClient;
    this.promptTemplateLoader = promptTemplateLoader;
    this.answerValidator = answerValidator;
    this.skillCatalog = skillCatalog;
    this.interactions = interactions;
    this.historyClient = historyClient;
    this.subagentService = subagentService;
    this.managedTasks = managedTasks;
    this.sessionLogStore = sessionLogStores.getIfAvailable();
    this.steers = steers;
    this.contextRefresh = contextRefresh;
    this.telemetry = runtimeServices.telemetry();
    this.toolOutputStore = toolOutputStores.getIfAvailable();
  }

  /** 返回写 SSE 的响应体；异常统一转换为 error 事件。 */
  public StreamingResponseBody stream(AssistantChatRequest request) {
    return outputStream -> {
      CancellationSource cancellation = new CancellationSource();

      try (Writer writer = new OutputStreamWriter(outputStream, StandardCharsets.UTF_8)) {
        SseSink sink = new SseSink(writer, cancellation);

        try {
          execute(request, sink, cancellation);
        } catch (IllegalArgumentException invalidRequest) {
          // 入参问题与模型端拒绝都会给出 INVALID_REQUEST，日志中必须能区分。
          LOG.log(
              System.Logger.Level.WARNING,
              "assistant request rejected: " + invalidRequest.getMessage()
          );
          sink.error("INVALID_REQUEST");
        } catch (RuntimeException failure) {
          LOG.log(System.Logger.Level.ERROR, "assistant turn failed", failure);
          sink.error("ASSISTANT_FAILED");
        } finally {
          sink.flushQuietly();
        }
      } catch (IOException disconnected) {
        // 客户端提前断开：取消本轮，避免继续消耗模型调用。
        cancellation.cancel();
      }
    };
  }

  private void execute(
      AssistantChatRequest request,
      SseSink sink,
      CancellationSource cancellation
  ) {
    SkillInvocation invocation = resolveSkillInvocation(
        normalizeQuestion(request.question()), request.labelerId());
    String question = invocation.question();
    List<AssistantChatRequest.HistoryItem> history = normalizeHistory(request.history());
    AssignmentSnapshot snapshot = AssignmentSnapshot.from(request);
    // 能力边界由 backend 判定后下发：缺省只给只读+提问，不擅自扩权。
    AssistantPermissionPolicy permissions = AssistantPermissionPolicy.of(request.permissions());
    // 任务 + 角色 + 权限 + 工具名单：本轮所有工具注册与执行都以这个作用域为准。
    AssistantToolScope scope = AssistantToolScope.main("chat", permissions).forTaskMode(snapshot.assistantMode());

    ModelRuntimeConfig config = modelConfigClient.resolve();
    sink.meta(config.modelName());

    ILlmRuntimePort llm = runtimeFactory.create(
        new ChatCompletionsEndpoint(
            config.apiBaseUrl(),
            config.useFullUrl(),
            config.apiKey(),
            config.modelName(),
            // backend 的模型配置域固定声明 responses；本链路固定走 Chat Completions，
            // 由 ChatCompletionsEndpoint 负责把 /responses 重写为 /chat/completions。
            ChatCompletionsEndpoint.WIRE_API_CHAT_COMPLETIONS
        ),
        resolveMaxTokensField(config.modelName()),
        properties.getZfr().isIncludeUsage(),
        false
    );

    SessionLog session = openSession(request, snapshot, config.modelName());

    if (session.size() == 0) {
      session.append(new SessionEventData.SystemMessage(new Message.System(
          "system-prompt",
          List.of(new TextBlock(systemPrompt())),
          new MessageSource.SystemPrompt()
      )));
      seedHistory(session, history, config.modelName());
    } else {
      // 已落盘会话以事件日志为唯一历史来源：忽略前端重发的 history，
      // 并先把上次被中断的一轮补记完整，避免半截的工具调用进入下一次请求。
      InterruptedSessionRecovery.recover(session);
    }

    // 会话跨作业共享：每轮都追加当前作业上下文，
    // 否则模型会把历史消息里其他作业的快照当成本次要回答的作业。
    appendTurnContext(session, snapshot);
    // 规范可以在对话里被创建或删除，目录只在变化时补一条，保证模型看到最新列表。
    appendSkillCatalog(session, request.labelerId());

    // /规范名 是标注员的显式指令：把规范全文插在本轮上下文之后，
    // 既不改写只追加的系统提示词，也不会被后续轮次的作业上下文覆盖。
    if (invocation.skill() != null) {
      appendSkillContext(session, invocation.skill());
      sink.skill(skillPayload(invocation.skill()));
    }

    AssistantUiBridge bridge = (callId, requestId, questions) -> {
      try {
        sink.question(questionPayload(callId, requestId, questions));
      } catch (RuntimeException ignored) {
        // 桥接约定不抛异常：推送失败只影响卡片展示，不影响本轮回答。
      }
    };

    // 字段建议同样只推前端、不写草稿：agent 侧没有落盘能力。
    AssistantPatchBridge patchBridge = proposal -> {
      try {
        sink.patch(patchPayload(proposal));
      } catch (RuntimeException ignored) {
        // 同上：卡片推送失败不应该让本轮回答失败。
      }
    };

    // 规范草稿同理：只推送待确认卡片，写盘由标注员确认后经 backend 触发。
    AssistantSkillBridge skillBridge = proposal -> {
      try {
        sink.skillProposal(skillProposalPayload(proposal));
      } catch (RuntimeException ignored) {
        // 卡片推送失败不影响本轮回答。
      }
    };

    // 预算与 Fork 历史属于本轮，重建快照工具时不能重置。
    SubagentBudget sharedBudget = new SubagentBudget(properties.getZfr().getSubagents());
    var forkSeed = CompletedTurnSeed.capture(session);
    Function<AssignmentSnapshot, IToolRuntimePort> toolFactory = fresh -> withResultBudget(AssistantTools.createRuntime(
        fresh,
        objectMapper,
        answerValidator,
        skillCatalog,
        interactions,
        bridge,
        properties.getZfr().getAskUserTimeoutMs(),
        scope.forTaskMode(fresh.assistantMode()),
        patchBridge,
        skillBridge,
        historyClient,
        request.labelerId(),
        session.sessionId(),
        extraTools(scope.forTaskMode(fresh.assistantMode()), fresh, request.labelerId(), session, cancellation.token(), sharedBudget, forkSeed),
        properties.getZfr().getEnabledPlugins()
    ));

    var tools = new RefreshingToolRuntime(toolFactory.apply(snapshot));
    var currentSnapshot = new AtomicReference<>(snapshot);
    var skillRefresh = new SkillContextRefresh(skillCatalog, objectMapper,
        request.labelerId(), invocation.skill());

    // 补充指令信箱：关闭时不创建，/steer 一律按「没有运行中的一轮」处理。
    SessionInbox inbox = openInbox(session, sink);

    ReactLoopAgent agent = new ReactLoopAgent(
        "labeler-assistant",
        blankToDefault(request.labelerId(), "labeler"),
        loopOptions(config),
        session,
        llm,
        tools,
        compactor(config, llm),
        inbox,
        telemetry
    );

    // 只在本轮执行期间可被 /steer 命中；注销以对象身份为准。
    agent.contexts(new ModelContextRegistry()
        .add(new ModelContextContributor() {
          private long waitRemainingMs = 30000;
          private boolean notices(ToolExecutionContext context) {
            var notices = managedTasks.drainNotices(session, request.labelerId(), currentSnapshot.get(), scope,
                new com.labelhub.agent.zfr.assistant.subagent.ManagedSubagentTasks.ToolPosition(context.turn(), context.step()));
            for (var notice : notices) sink.event("subagent_notice", objectMapper.valueToTree(notice).toString());
            return !notices.isEmpty();
          }
          private boolean refreshSnapshot(CancellationToken token) {
            var reply = contextRefresh.refresh(session.sessionId(), request.labelerId(), currentSnapshot.get(),
                event -> sink.event("context_request", objectMapper.valueToTree(event).toString()), token);
            // 权限撤销时停止；新增权限也不能突破本轮最初的作用域。
            var latestPermissions = reply.permissions() == null ? java.util.Set.<String>of()
                : reply.permissions().stream().filter(java.util.Objects::nonNull)
                    .map(value -> value.trim().toLowerCase(Locale.ROOT)).collect(Collectors.toSet());
            for (String permission : List.of("read", "interact", "propose", "history", "skill", "review")) {
              if (permissions.grants(permission) && !latestPermissions.contains(permission))
                throw new IllegalStateException("CONTEXT_PERMISSION_REVOKED");
            }
            AssignmentSnapshot fresh = AssignmentSnapshot.from(reply);
            boolean changed = !fresh.equals(currentSnapshot.get());
            if (changed) {
              tools.replace(toolFactory.apply(fresh));
              currentSnapshot.set(fresh);
              appendTurnContext(session, fresh);
              sink.event("context_refreshed", "{\"changed\":true}");
            }
            return changed;
          }
          public void contribute(SessionLog log, ToolExecutionContext context,
              CancellationToken token) {
            refreshSnapshot(token);
            appendSkillCatalog(session, request.labelerId());
            skillRefresh.contribute(log, context, token);
            notices(context);
          }
          public boolean beforeTurnEnd(SessionLog log, ToolExecutionContext context,
              CancellationToken token) {
            boolean changed = refreshSnapshot(token);
            appendSkillCatalog(session, request.labelerId());
            changed |= skillRefresh.refresh(log, token);
            if (notices(context) || changed) return true;
            long started = System.nanoTime();
            boolean waited = managedTasks.awaitNotice(session, request.labelerId(), currentSnapshot.get(), token, waitRemainingMs);
            waitRemainingMs = Math.max(0, waitRemainingMs - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            boolean delivered = notices(context);
            // 等待期间也可能发生人工编辑；接受最终答案前再核对一次。
            if (waited)
              delivered |= refreshSnapshot(token) | skillRefresh.refresh(log, token);
            return delivered;
          }
        }));
    agent.maxParallelTools(properties.getZfr().getMaxParallelTools());
    steers.register(session.sessionId(), agent);

    AtomicInteger answerLength = new AtomicInteger();
    Map<String, Long> toolStartedAt = new ConcurrentHashMap<>();
    ReactLoopListener listener = new ReactLoopListener() {
      @Override
      public void onChunk(long turn, long step, StreamChunk chunk) {
        if (chunk instanceof StreamChunk.TextDelta delta) {
          answerLength.addAndGet(delta.text().length());
          sink.delta(delta.text());
        }
      }

      @Override
      public void onToolStarted(long turn, long step, ToolCallBlock call) {
        toolStartedAt.put(call.id(), System.nanoTime());
        emitToolStarted(sink, call);
      }

      @Override
      public void onToolResult(
          long turn,
          long step,
          ToolCallBlock call,
          ToolExecutionResult result
      ) {
        emitToolResult(sink, call, result, toolStartedAt.remove(call.id()));
      }
    };

    Message.User userMessage = new Message.User(
        "user-" + UUID.randomUUID(),
        List.of(new TextBlock(question)),
        new MessageSource.User()
    );

    TurnEndReason reason;

    try {
      reason = agent.runTurn(userMessage, cancellation.token(), listener);
    } finally {
      // 先注销入口再收尾：本轮已经不会再领取新的补充指令。
      steers.unregister(session.sessionId(), agent);
      try { tools.close(); } catch (Exception failure) { LOG.log(System.Logger.Level.WARNING, "Tool plugins cleanup failed", failure); }
    }

    commitSessionState(session, reason);
    // 用量在 done 之前下发：前端可以把它挂在「本轮已结束」的气泡下面。
    sink.usage(usagePayload(session));
    finish(reason, answerLength.get(), sink);
  }

  /**
   * 按 backend 校验过的 sessionKey 打开会话。
   *
   * 未配置存储、没有 sessionKey 或读取失败时退化为纯内存会话：
   * 会话持久化是增强能力，不应该成为助手回答的前提。
   */
  private SessionLog openSession(
      AssistantChatRequest request,
      AssignmentSnapshot snapshot,
      String modelName
  ) {
    String sessionKey = normalizeSessionKey(request.sessionKey());
    // 会话按标注员归属、跨作业共享，因此不把当前作业写进会话归属：
    // 作业信息只作为本轮的上下文消息出现。
    SessionMetadata metadata = new SessionMetadata(
        "labeler-assistant",
        null,
        null,
        null,
        parseId(request.labelerId()),
        modelName,
        snapshot.taskTitle()
    );

    if (sessionKey == null) {
      return new SessionLog("labeler-assistant-" + UUID.randomUUID(), metadata, null);
    }

    if (sessionLogStore == null) {
      return new SessionLog(sessionKey, metadata, null);
    }

    try {
      return SessionLog.open(sessionKey, metadata, sessionLogStore);
    } catch (RuntimeException failure) {
      // 用户看到的是「历史丢了」，这里必须把原因和配置项写出来，否则只能靠猜。
      LOG.log(System.Logger.Level.WARNING,
          "session restore failed; this turn continues in memory and history will not be saved. "
              + "check LABELHUB_ZFR_DB_URL / LABELHUB_ZFR_DB_USERNAME / LABELHUB_ZFR_DB_PASSWORD; cause: "
              + SessionStoreFailures.describe(failure));
      return new SessionLog(sessionKey, metadata, null);
    }
  }

  /** 把本轮要回答的作业写成一条系统消息，而不改写只追加的系统提示词。 */
  private void appendTurnContext(SessionLog session, AssignmentSnapshot snapshot) {
    session.append(new SessionEventData.SystemMessage(new Message.System(
        "turn-context-" + UUID.randomUUID(),
        List.of(new TextBlock(promptTemplateLoader.renderTurnContext(snapshot))),
        new MessageSource.SystemPrompt()
    )));
  }

  /**
   * 规范目录只在变化时补一条系统消息。
   *
   * 会话提示词只在创建时写一次，而规范可以在对话里被创建或删除；
   * 用「目录签名」作为消息 ID，同一份目录就不会每轮重复占用上下文，
   * 目录变化（或旧消息被压缩隐藏）时再补一次。
   */
  private void appendSkillCatalog(SessionLog session, String labelerId) {
    String index = skillCatalog.renderIndex(labelerId);

    if (index.isBlank()) index = "## 可用标注规范（Skills）\n当前没有可用规范，历史已删除的规范不得继续作为有效口径。";

    String messageId = "skill-catalog-"
        + Integer.toHexString(index.hashCode())
        + "-"
        + index.length();
    int visibleFrom = session.visibleFromIndex();

    String latestCatalog = null;
    for (var event : session.events()) {
      if (event.seq() >= visibleFrom && event.data() instanceof SessionEventData.SystemMessage system
          && system.message().id().startsWith("skill-catalog-")) latestCatalog = system.message().id();
    }
    if (messageId.equals(latestCatalog)) return;

    session.append(new SessionEventData.SystemMessage(new Message.System(
        messageId,
        List.of(new TextBlock(index)),
        new MessageSource.SystemPrompt()
    )));
  }

  /**
   * 接收标注员对主动提问的回答。
   *
   * 只按 requestId 唤醒等待中的工具：请求 ID 由 agent 生成、一次性有效；
   * backend 已经校验过会话归属，这里再比对会话键防止串答。
   *
   * @return 是否成功送达等待中的工具
   */
  public boolean answer(AssistantAnswerRequest request) {
    if (request == null || request.requestId() == null || request.requestId().isBlank()) {
      throw new IllegalArgumentException("requestId is required");
    }

    ObjectNode payload = objectMapper.createObjectNode();
    payload.put("skipped", Boolean.TRUE.equals(request.skipped()));
    var answers = payload.putArray("answers");

    if (request.answers() != null) {
      for (AssistantAnswerRequest.Answer answer : request.answers()) {
        if (answer == null) {
          continue;
        }

        ObjectNode node = answers.addObject();
        node.put("questionId", answer.questionId() == null ? "" : answer.questionId());
        var selected = node.putArray("selected");

        if (answer.selected() != null) {
          for (String value : answer.selected()) {
            if (value != null && !value.isBlank()) {
              selected.add(value.trim());
            }
          }
        }

        node.put("freeText", answer.freeText() == null ? "" : answer.freeText().trim());
      }
    }

    return interactions.answer(request.sessionKey(), request.requestId().trim(), payload.toString());
  }

  /**
   * 接住运行中补充指令。
   *
   * 只做入队：真正的领取发生在循环的步骤边界，前端通过 SSE 的 inbox 事件
   * 观察「已排队 / 已领取 / 未执行」三种状态。
   */
  public SteerOutcome steer(AssistantSteerRequest request) {
    if (request == null) {
      throw new IllegalArgumentException("steer request is required");
    }
    if (!properties.getZfr().getInbox().isEnabled()) {
      return new SteerOutcome(
          SteerOutcome.Status.BUSY,
          null,
          "运行中补充指令已关闭，请作为新消息发送");
    }

    String question = normalizeQuestion(request.message());
    String sessionKey = normalizeSessionKey(request.sessionKey());

    if (sessionKey == null) {
      throw new IllegalArgumentException("sessionKey is required");
    }

    return steers.steer(sessionKey, new Message.User(
        "steer-" + UUID.randomUUID(),
        List.of(new TextBlock(question)),
        new MessageSource.User()
    ));
  }

  /** 按配置创建信箱，并把排队/领取/未执行推成 SSE inbox 事件。 */
  private SessionInbox openInbox(SessionLog session, SseSink sink) {
    if (!properties.getZfr().getInbox().isEnabled()) {
      return null;
    }

    SessionInbox inbox = new SessionInbox(
        session, properties.getZfr().getInbox().getMaxPending());

    inbox.listener(new SessionInbox.Listener() {
      @Override
      public void queued(Message.User message) {
        emitInbox(sink, "queued", message);
      }

      @Override
      public void claimed(Message.User message) {
        emitInbox(sink, "claimed", message);
      }

      @Override
      public void unclaimed(String messageId) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("state", "unclaimed");
        node.put("messageId", messageId);
        sink.inbox(node.toString());
      }
    });

    return inbox;
  }

  /** 超长结果只在工具运行层缩略，循环与各工具无需感知存储。 */
  private IToolRuntimePort withResultBudget(IToolRuntimePort tools) {
    AgentZfrProperties.ToolOutput output = properties.getZfr().getToolOutput();

    if (toolOutputStore == null || !output.isEnabled() || !properties.getZfr().getEnabledPlugins().contains("tool-output") || output.getMaxInlineTokens() <= 0) {
      return tools;
    }

    return new ToolResultSizePolicy(
        tools, toolOutputStore, new TokenEstimator(), output.getMaxInlineTokens());
  }

  private void emitInbox(SseSink sink, String state, Message.User message) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("state", state);
    node.put("messageId", message.id());
    node.put("text", truncate(textOf(message), INBOX_PREVIEW));
    sink.inbox(node.toString());
  }

  /** 补充指令只推预览：正文已经作为用户消息写入会话，无需重复传输。 */
  private static String textOf(Message.User message) {
    StringBuilder text = new StringBuilder();

    for (ContentBlock block : message.content()) {
      if (block instanceof TextBlock value) {
        text.append(value.text());
      }
    }

    return text.toString();
  }

  /** 系统提示词只描述角色与规则：规范目录随每轮上下文刷新，不写死在会话开头。 */
  private String systemPrompt() {
    return promptTemplateLoader.render(PROMPT_FILE);
  }

  /**
   * 解析问题里的 /规范名 指令。
   *
   * 名称不存在时不报错：可能只是一句以斜杠开头的普通提问，
   * 交给模型解释比直接给标注员一个 INVALID_REQUEST 更有用。
   */
  private SkillInvocation resolveSkillInvocation(String question, String labelerId) {
    if (question == null || !question.startsWith("/")) {
      return new SkillInvocation(question, null);
    }

    int separator = question.indexOf(' ');
    String name = separator < 0 ? question.substring(1) : question.substring(1, separator);
    Optional<LoadedSkill> skill = skillCatalog.load(name, labelerId);

    if (skill.isEmpty()) {
      return new SkillInvocation(question, null);
    }

    String rest = separator < 0 ? "" : question.substring(separator + 1).trim();
    return new SkillInvocation(rest.isBlank() ? DEFAULT_SKILL_QUESTION : rest, skill.get());
  }

  /** 显式选择的规范以开发者消息注入；ID 保留版本供恢复后刷新。 */
  private void appendSkillContext(SessionLog session, LoadedSkill skill) {
    String name = skill.summary().name();

    session.append(new SessionEventData.DeveloperMessage(new Message.Developer(
        "skill-live:" + name + ":" + skill.version(),
        List.of(new TextBlock(
            "标注规范 " + name + " 全文（标注员本轮用 /" + name
                + " 显式指定，须优先遵循本规范）：\n\n" + skill.body())),
        new MessageSource.SystemPrompt()
    )));
  }

  private void emitToolStarted(SseSink sink, ToolCallBlock call) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("callId", call.id());
    node.put("name", call.name());
    node.put("status", "running");
    node.put("arguments", truncate(call.arguments(), TOOL_ARGUMENT_PREVIEW));
    sink.tool(node.toString());
  }

  private void emitToolResult(
      SseSink sink,
      ToolCallBlock call,
      ToolExecutionResult result,
      Long startedAtNanos
  ) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("callId", call.id());
    node.put("name", call.name());
    node.put("status", result.isError() ? "error" : "success");
    node.put("isError", result.isError());
    node.put("resultPreview", truncate(textOf(result.content()), TOOL_RESULT_PREVIEW));

    if (result.errorCode() != null) {
      node.put("errorCode", result.errorCode());
    }

    node.put(
        "elapsedMs",
        startedAtNanos == null
            ? 0L
            : Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L));
    sink.tool(node.toString());
  }

  private String questionPayload(
      String callId,
      String requestId,
      List<AssistantQuestion> questions
  ) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("callId", callId);
    node.put("requestId", requestId);
    node.set("questions", objectMapper.valueToTree(questions));
    return node.toString();
  }

  /** 字段建议事件；value 保持 JSON 原样，由前端按字段类型渲染。 */
  private String patchPayload(AssistantPatchProposal proposal) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("proposalId", proposal.proposalId());
    node.put("callId", proposal.callId());
    node.put("summary", proposal.summary());

    ArrayNode items = node.putArray("items");

    for (AssistantPatchProposal.Item item : proposal.items()) {
      ObjectNode target = items.addObject();
      target.put("fieldPath", item.fieldPath());
      target.put("label", item.label());
      target.set("value", item.value());
      target.put("reason", item.reason());
      target.set("evidence", item.evidence());
      target.set("ruleBasis", item.ruleBasis());

      if (item.confidence() != null) {
        target.put("confidence", item.confidence());
      }
    }

    return node.toString();
  }

  private String skillPayload(LoadedSkill skill) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("name", skill.summary().name());
    node.put("description", skill.summary().description());
    node.put("source", skill.summary().source());
    return node.toString();
  }

  /** 规范草稿事件；正文随卡片下发，用户确认时前端再提交保存。 */
  private String skillProposalPayload(AssistantSkillProposal proposal) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("proposalId", proposal.proposalId());
    node.put("callId", proposal.callId());
    node.put("name", proposal.name());
    node.put("description", proposal.description());
    node.put("whenToUse", proposal.whenToUse());
    node.put("content", proposal.content());
    node.put("existing", proposal.existing());
    node.put("baseVersion", proposal.baseVersion());
    node.put("beforeDescription", proposal.beforeDescription());
    node.put("beforeWhenToUse", proposal.beforeWhenToUse());
    node.put("beforeContent", proposal.beforeContent());
    return node.toString();
  }

  /**
   * 本轮用量事件。
   *
   * 只下发事实，不做估值：网关没开 include_usage 时 calls 为 0，
   * 前端据此隐藏或用 untrackedSteps 提示「本轮无法统计」。
   */
  private String usagePayload(SessionLog session) {
    long turn = currentTurn(session);
    SessionTokenUsage turnUsage = turn < 0
        ? SessionTokenUsage.EMPTY
        : SessionTokenUsage.readTurn(session, turn);
    SessionTokenUsage sessionUsage = SessionTokenUsage.read(session);

    ObjectNode node = objectMapper.createObjectNode();

    if (turn >= 0) {
      node.put("turn", turn);
    }

    node.set("turnTotals", usageTotals(turnUsage.total()));
    node.set("sessionTotals", usageTotals(sessionUsage.total()));

    if (turnUsage.untrackedCalls() > 0) {
      node.put("untrackedSteps", turnUsage.untrackedCalls());
    }

    return node.toString();
  }

  private ObjectNode usageTotals(TokenUsageTotals totals) {
    ObjectNode node = objectMapper.createObjectNode();
    node.put("calls", totals.calls());
    node.put("reportedCalls", totals.reportedCalls());
    node.put("inputTokens", totals.inputTokens());
    node.put("outputTokens", totals.outputTokens());
    node.put("totalTokens", totals.totalTokens());

    // 可选字段未知时不写：前端不用区分 0 与「网关没报」。
    if (totals.cacheReadTokens() != null) {
      node.put("cacheReadTokens", totals.cacheReadTokens());
    }
    if (totals.cacheWriteTokens() != null) {
      node.put("cacheWriteTokens", totals.cacheWriteTokens());
    }
    if (totals.reasoningTokens() != null) {
      node.put("reasoningTokens", totals.reasoningTokens());
    }

    return node;
  }

  /** 最近的轮次编号；还没有结束过任何一轮时返回 -1。 */
  private static long currentTurn(SessionLog session) {
    List<SessionEvent> events = session.events();

    for (int index = events.size() - 1; index >= 0; index--) {
      SessionEventData data = events.get(index).data();

      if (data instanceof SessionEventData.TurnEnd end) {
        return end.turn();
      }
    }

    return -1L;
  }

  private static String textOf(List<ContentBlock> content) {
    StringBuilder builder = new StringBuilder();

    for (ContentBlock block : content) {
      if (block instanceof TextBlock text) {
        if (builder.length() > 0) {
          builder.append('\n');
        }
        builder.append(text.text());
      }
    }

    return builder.toString();
  }

  private static String truncate(String value, int maxLength) {
    if (value == null) {
      return "";
    }

    return value.length() <= maxLength ? value : value.substring(0, maxLength) + "…";
  }

  /** 解析 /规范名 之后的提问与已加载规范。 */
  private record SkillInvocation(String question, LoadedSkill skill) {}

  /** 把本轮结束原因写入会话状态，供列表页与故障排查使用。 */
  private void commitSessionState(SessionLog session, TurnEndReason reason) {
    if (reason instanceof TurnEndReason.Completed || reason instanceof TurnEndReason.MaxTokens) {
      session.commitState(SessionState.STATUS_COMPLETED, null, null);
    } else if (reason instanceof TurnEndReason.Aborted aborted) {
      session.commitState(SessionState.STATUS_ABORTED, "ABORTED", aborted.detail());
    } else if (reason instanceof TurnEndReason.Interrupted interrupted) {
      session.commitState(SessionState.STATUS_INTERRUPTED, "INTERRUPTED", interrupted.detail());
    } else if (reason instanceof TurnEndReason.Error error) {
      session.commitState(SessionState.STATUS_FAILED, error.code(), error.message());
    }
  }

  /** 会话键由 backend 生成，这里只做长度约束，避免异常键写坏索引列。 */
  private String normalizeSessionKey(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }

    String key = value.trim();

    if (key.length() > 128) {
      throw new IllegalArgumentException("assistant session key is too long");
    }

    return key;
  }

  /** 快照里的 ID 都是字符串，解析失败时按未知处理，不阻断本轮。 */
  private static Long parseId(String value) {
    if (value == null || value.isBlank()) {
      return null;
    }

    try {
      return Long.parseLong(value.trim());
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  private ReactLoopOptions loopOptions(ModelRuntimeConfig config) {
    AgentZfrProperties.Zfr zfr = properties.getZfr();

    return new ReactLoopOptions(
        PROVIDER,
        config.modelName(),
        // 兼容网关对 reasoning_effort 的支持不稳定，默认不下发。
        zfr.isSendReasoningEffort() ? config.reasoningEffortOrNull() : null,
        zfr.isSendTemperature() ? zfr.getTemperature() : null,
        zfr.getMaxOutputTokens(),
        List.of(),
        zfr.getMaxSteps()
    );
  }

  /** 输出上限字段优先取显式配置，未配置时按模型名推断。 */
  private String resolveMaxTokensField(String modelName) {
    String configured = properties.getZfr().getMaxTokensField();

    if (configured != null && !configured.isBlank()) {
      return configured.trim();
    }

    return ChatCompletionsRuntimeFactory.defaultMaxTokensField(modelName);
  }

  private ContextCompactor compactor(ModelRuntimeConfig config, ILlmRuntimePort llm) {
    return runtimeServices.compaction(config, llm);
  }

  /**
   * 本轮额外注册的工具。
   *
   * read_tool_result 只在结果存储开启时注册：没有缩略就不会出现恢复地址，
   * 一个永远失败的读取工具只会误导模型。子 Agent 复核需要 backend 下发
   * review 权限，并且每轮单独一份预算：运行次数、并发、步骤与工具调用都由
   * 它约束，不会跨轮累积。
   */
  private List<RuntimeTool> extraTools(
      AssistantToolScope scope,
      AssignmentSnapshot snapshot,
      String labelerId,
      SessionLog session,
      CancellationToken parentCancellation,
      SubagentBudget budget,
      CompletedTurnSeed forkSeed
  ) {
    List<RuntimeTool> tools = new ArrayList<>();
    AgentZfrProperties.ToolOutput output = properties.getZfr().getToolOutput();

    if (toolOutputStore != null
        && output.isEnabled()
        && scope.allows(ReadToolResultTool.NAME)) {
      tools.add(new ReadToolResultTool(
          toolOutputStore, objectMapper, output.getMaxReadCharacters()));
    }

    if (properties.getZfr().getSubagents().isEnabled()
        && scope.permissions().grants(AssistantPermissionPolicy.REVIEW)) {
      tools.add(new DelegateReviewTool(
          snapshot, objectMapper, subagentService, scope, budget, labelerId, session));
      tools.add(new com.labelhub.agent.zfr.assistant.tool.ManagedSubagentTool(managedTasks, session, snapshot, labelerId, scope, budget, objectMapper, false, parentCancellation, forkSeed));
      tools.add(new com.labelhub.agent.zfr.assistant.tool.ManagedSubagentTool(managedTasks, session, snapshot, labelerId, scope, budget, objectMapper, true, parentCancellation, forkSeed));
    }

    return List.copyOf(tools);
  }

  private void seedHistory(
      SessionLog session,
      List<AssistantChatRequest.HistoryItem> history,
      String modelName
  ) {
    int index = 0;

    for (AssistantChatRequest.HistoryItem item : history) {
      index++;
      String id = "history-" + index;

      if ("user".equals(item.role())) {
        session.append(new SessionEventData.UserMessage(new Message.User(
            id,
            List.of(new TextBlock(item.content())),
            new MessageSource.User()
        )));
      } else {
        session.append(new SessionEventData.AssistantMessage(
            0,
            0,
            new Message.Assistant(
                id,
                List.of(new TextBlock(item.content())),
                new MessageSource.Model(PROVIDER, modelName)
            ),
            false
        ));
      }
    }
  }

  private void finish(TurnEndReason reason, int answerLength, SseSink sink) {
    if (reason instanceof TurnEndReason.Completed) {
      sink.done();
      return;
    }

    if (reason instanceof TurnEndReason.MaxTokens) {
      // 已有可见内容时按完成处理，避免前端把部分回答当作失败。
      if (answerLength > 0) {
        sink.done();
      } else {
        sink.error("MAX_TOKENS");
      }
      return;
    }

    if (reason instanceof TurnEndReason.Aborted aborted) {
      LOG.log(System.Logger.Level.INFO, "assistant turn aborted: " + aborted.detail());
      sink.error("ABORTED");
      return;
    }

    if (reason instanceof TurnEndReason.Error error) {
      LOG.log(
          System.Logger.Level.WARNING,
          "assistant turn error: " + error.code() + " " + error.message()
      );
      sink.error(error.code());
      return;
    }

    sink.error("TURN_INCOMPLETE");
  }

  private String normalizeQuestion(String value) {
    String question = value == null ? "" : value.trim();

    if (question.isBlank() || question.length() > MAX_QUESTION_LENGTH) {
      throw new IllegalArgumentException("assistant question must be 1-500 characters");
    }

    return question;
  }

  private List<AssistantChatRequest.HistoryItem> normalizeHistory(
      List<AssistantChatRequest.HistoryItem> history
  ) {
    if (history == null || history.isEmpty()) {
      return List.of();
    }

    int from = Math.max(0, history.size() - MAX_HISTORY_ITEMS);
    List<AssistantChatRequest.HistoryItem> normalized = new ArrayList<>();

    for (AssistantChatRequest.HistoryItem item : history.subList(from, history.size())) {
      if (item == null || item.content() == null) {
        continue;
      }

      String role = item.role() == null ? "" : item.role().trim().toLowerCase(Locale.ROOT);
      String content = item.content().trim();

      if (content.isBlank() || !List.of("user", "assistant").contains(role)) {
        continue;
      }

      if (content.length() > MAX_HISTORY_CONTENT_LENGTH) {
        content = content.substring(0, MAX_HISTORY_CONTENT_LENGTH) + "...";
      }

      normalized.add(new AssistantChatRequest.HistoryItem(role, content));
    }

    return List.copyOf(normalized);
  }

  private static String blankToDefault(String value, String fallback) {
    return value == null || value.isBlank() ? fallback : value.trim();
  }

  /** 把本轮事件写成前端已有的 SSE 协议：meta / delta / done / error，
   * 并补充 tool / question / skill / patch / skill_proposal 五类增强事件。 */
  private static final class SseSink {

    private final Writer writer;
    private final CancellationSource cancellation;
    private volatile boolean broken;

    private SseSink(Writer writer, CancellationSource cancellation) {
      this.writer = writer;
      this.cancellation = cancellation;
    }

    private void meta(String modelName) {
      event("meta", modelName);
    }

    private void delta(String text) {
      event("delta", text);
    }

    /** 工具执行状态；payload 是 JSON 字符串，前端按 callId 合并成一张卡片。 */
    private void tool(String payload) {
      event("tool", payload);
    }

    /** 主动提问；前端渲染问答卡片，回答后走独立 HTTP 端点回传。 */
    private void question(String payload) {
      event("question", payload);
    }

    /** 本轮显式加载的标注规范，用于在气泡上方展示来源。 */
    private void skill(String payload) {
      event("skill", payload);
    }

    /** 待确认的字段建议；前端渲染成卡片，应用前必须回写审计。 */
    private void patch(String payload) {
      event("patch", payload);
    }

    /** 待确认的规范草稿；写盘同样要标注员确认。 */
    private void skillProposal(String payload) {
      event("skill_proposal", payload);
    }

    /** 本轮 token 用量；在 done 之前下发，前端挂在气泡下方。 */
    private void usage(String payload) {
      event("usage", payload);
    }

    /**
     * 补充指令的排队/领取/未执行；payload 是 JSON 字符串。
     *
     * 这个事件可能从 /steer 请求线程写入，因此写入口统一加锁，
     * 避免与模型增量输出交错成半截 SSE 帧。
     */
    private void inbox(String payload) {
      event("inbox", payload);
    }

    private void done() {
      event("done", "DONE");
    }

    private void error(String code) {
      event("error", code == null || code.isBlank() ? "ASSISTANT_FAILED" : code);
    }

    private void event(String event, String data) {
      synchronized (this) {
        if (broken) {
          return;
        }

        try {
          writer.write("event: ");
          writer.write(event);
          writer.write("\n");
          writeData(data);
          writer.write("\n");
          writer.flush();
        } catch (IOException failure) {
          // 写失败说明连接已断开，本轮不再继续。
          broken = true;
          cancellation.cancel();
        }
      }
    }

    private void writeData(String data) throws IOException {
      String value = data == null ? "" : data;

      if (value.isEmpty()) {
        writer.write("data: \n");
        return;
      }

      int start = 0;

      while (true) {
        int end = value.indexOf('\n', start);
        String line = end < 0 ? value.substring(start) : value.substring(start, end);
        writer.write("data: ");
        writer.write(line);
        writer.write("\n");

        if (end < 0) {
          break;
        }
        start = end + 1;
      }
    }

    private void flushQuietly() {
      if (broken) {
        return;
      }

      try {
        writer.flush();
      } catch (IOException ignored) {
        // 连接已断开，没有可恢复的动作。
      }
    }
  }
}
