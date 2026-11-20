package com.labelhub.agent.zfr.assistant.subagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.model.ModelRuntimeConfig;
import com.labelhub.agent.zfr.assistant.permission.AssistantToolScope;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.tool.AssistantTools;
import com.labelhub.agent.zfr.assistant.tool.SubmitFindingsTool;
import com.labelhub.agent.zfr.assistant.validation.AssistantAnswerValidator;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.infrastructure.backend.BackendModelConfigClient;
import com.labelhub.agent.zfr.infrastructure.llm.ChatCompletionsEndpoint;
import com.labelhub.agent.zfr.infrastructure.llm.ChatCompletionsRuntimeFactory;
import com.labelhub.agent.zfr.runtime.CancellationSource;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.ILlmRuntimePort;
import com.labelhub.agent.zfr.runtime.IToolRuntimePort;
import com.labelhub.agent.zfr.runtime.ReactLoopAgent;
import com.labelhub.agent.zfr.runtime.ReactLoopOptions;
import com.labelhub.agent.zfr.runtime.llm.ContentBlock;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.TokenUsageTotals;
import com.labelhub.agent.zfr.runtime.session.ISessionLogStore;
import com.labelhub.agent.zfr.runtime.session.SessionEvent;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.runtime.session.SessionMetadata;
import com.labelhub.agent.zfr.runtime.session.SessionTokenUsage;
import com.labelhub.agent.zfr.runtime.session.TurnEndReason;
import com.labelhub.agent.zfr.runtime.telemetry.IRuntimeTelemetry;
import com.labelhub.agent.zfr.runtime.tool.BoundedToolRuntime;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/**
 * 子 Agent 分工执行器。
 *
 * 主助手通过 delegate_review 一次派发规范、字段、证据三类只读复核：
 *   - 每个子 Agent 拥有独立会话、独立 Loop、独立工具作用域；
 *   - 工具作用域从父作用域收窄，权限只保留只读，不能写、不能问、不能查历史；
 *   - 步骤、工具调用、并发与总耗时都由 {@link SubagentBudget} 限制；
 *   - 子 Agent 只回传结构化结论，主助手负责汇总与面向标注员表达。
 *
 * 子会话照常写入会话库（agent_code 为 labeler-assistant-subagent，不会混进主对话列表），
 * 并在轮次结束后提交状态；用量同时写进父会话的 subagent/usage 事件，
 * 这样父会话统计不会因为「大头开销在子 Agent」而看起来偏低。
 */
@Service
public class AssistantSubagentService {

  private static final System.Logger LOG =
      System.getLogger(AssistantSubagentService.class.getName());

  private static final String PROVIDER = "chat-completions";

  /** 子会话的 agent_code：与主助手会话分开，避免污染标注员的对话列表。 */
  private static final String CHILD_AGENT_CODE = "labeler-assistant-subagent";

  private static final int MAX_RESULT_SUMMARY_LENGTH = 600;

  private final ObjectMapper objectMapper;
  private final AgentZfrProperties properties;
  private final ChatCompletionsRuntimeFactory runtimeFactory;
  private final com.labelhub.agent.zfr.config.RuntimeServicePlugins runtimeServices;
  private final BackendModelConfigClient modelConfigClient;
  private final AssistantAnswerValidator answerValidator;
  private final AssistantSkillCatalog skillCatalog;

  /** 未配置存储时为 null：子会话退化为纯内存，与主会话降级口径一致。 */
  private final ISessionLogStore sessionLogStore;

  private final ExecutorService executor;

  /** 子 Agent 也上报 turn/step/model/tool：否则父会话的耗时无法解释。 */
  private final IRuntimeTelemetry telemetry;

  public AssistantSubagentService(
      ObjectMapper objectMapper,
      AgentZfrProperties properties,
      com.labelhub.agent.zfr.config.RuntimeServicePlugins runtimeServices,
      BackendModelConfigClient modelConfigClient,
      AssistantAnswerValidator answerValidator,
      AssistantSkillCatalog skillCatalog,
      ObjectProvider<ISessionLogStore> sessionLogStores
  ) {
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
    this.properties = Objects.requireNonNull(properties, "properties");
    this.runtimeServices = Objects.requireNonNull(runtimeServices, "runtimeServices");
    this.runtimeFactory = runtimeServices.models();
    this.modelConfigClient = Objects.requireNonNull(modelConfigClient, "modelConfigClient");
    this.answerValidator = Objects.requireNonNull(answerValidator, "answerValidator");
    this.skillCatalog = Objects.requireNonNull(skillCatalog, "skillCatalog");
    this.sessionLogStore = sessionLogStores == null ? null : sessionLogStores.getIfAvailable();
    this.telemetry = runtimeServices.telemetry();
    this.executor = Executors.newCachedThreadPool(daemonThreads("zfr-subagent-"));
  }

  /**
   * 并行执行一组复核，按传入顺序返回结果。
   *
   * 整体受一个 deadline 约束：超出后取消仍在运行的子 Agent 并返回 timeout，
   * 不让一次派发把父请求拖到模型超时。
   */
  public List<SubagentResult> review(
      AssignmentSnapshot snapshot,
      String labelerId,
      AssistantToolScope parentScope,
      List<SubagentProfile> profiles,
      SubagentBudget budget,
      String note,
      CancellationToken cancellation
  ) {
    Objects.requireNonNull(snapshot, "snapshot");
    Objects.requireNonNull(parentScope, "parentScope");
    Objects.requireNonNull(profiles, "profiles");
    Objects.requireNonNull(budget, "budget");
    Objects.requireNonNull(cancellation, "cancellation");

    if (profiles.isEmpty()) {
      return List.of();
    }

    cancellation.throwIfCancelled();

    List<SubagentResult> results =
        new ArrayList<>(java.util.Collections.nCopies(profiles.size(), null));
    List<Running> running = new ArrayList<>();

    // 整体 deadline 从派发开始算：占并发槽的等待时间也算在内，
    // 否则「排队等槽 + 自己跑」会让一次派发拖出两倍超时。
    long deadline = System.nanoTime()
        + TimeUnit.MILLISECONDS.toNanos(budget.timeoutMs());

    for (int index = 0; index < profiles.size(); index++) {
      SubagentProfile profile = profiles.get(index);

      if (System.nanoTime() >= deadline) {
        results.set(index, skipped(profile, "SUBAGENT_DEADLINE_EXCEEDED",
            "本次派发已到时间上限，该角色未执行"));
        continue;
      }

      SubagentBudget.Permit permit = budget.acquire(cancellation);

      if (permit == null) {
        results.set(index, skipped(profile, "SUBAGENT_BUDGET_EXCEEDED",
            "本轮子 Agent 派发额度或并发已用完，未执行该角色的复核"));
        continue;
      }

      if (System.nanoTime() >= deadline) {
        // 等到槽位时整体时间已用完：释放槽位并如实标记未执行。
        permit.close();
        results.set(index, skipped(profile, "SUBAGENT_DEADLINE_EXCEEDED",
            "等待并发槽位时已到时间上限，该角色未执行"));
        continue;
      }

      CancellationSource childSource = new CancellationSource();
      CancellationToken.Registration parentRegistration =
          cancellation.onCancel(childSource::cancel);
      int resultIndex = index;
      long startedAt = System.nanoTime();

      Future<SubagentResult> future = executor.submit(() -> {
        try {
          return runOne(profile, snapshot, labelerId, parentScope, permit,
              childSource.token(), note);
        } catch (RuntimeException failure) {
          LOG.log(System.Logger.Level.WARNING,
              "subagent " + profile.id() + " failed", failure);
          return SubagentResult.failed(
              profile,
              "error",
              "SUBAGENT_FAILED",
              "子 Agent 执行失败：" + messageOf(failure),
              elapsedMillis(startedAt));
        } finally {
          permit.close();
          parentRegistration.close();
        }
      });

      running.add(new Running(resultIndex, profile, childSource, future, startedAt));
    }

    for (Running entry : running) {
      long remaining = deadline - System.nanoTime();

      if (remaining <= 0) {
        cancel(entry);
        results.set(entry.index(), settleTimeout(entry));
        continue;
      }

      try {
        SubagentResult result = entry.future().get(remaining, TimeUnit.NANOSECONDS);

        if (result == null) {
          cancel(entry);
          results.set(entry.index(), settleTimeout(entry));
        } else {
          results.set(entry.index(), result);
        }
      } catch (TimeoutException timeout) {
        cancel(entry);
        results.set(entry.index(), settleTimeout(entry));
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        cancel(entry);
        // 取消只发信号，仍需等待真实结果，不能丢弃已产生的用量或让工具遗留在后台。
        SubagentResult settled = settle(entry);
        SubagentResult aborted = SubagentResult.failed(entry.profile(), "error", "SUBAGENT_INTERRUPTED",
            "父线程被中断，已等待子任务结算", elapsedMillis(entry.startedAt()));
        results.set(entry.index(), settled == null ? aborted : aborted.withUsage(settled.sessionId(), settled.usage()));
      } catch (ExecutionException failure) {
        results.set(entry.index(), SubagentResult.failed(
            entry.profile(),
            "error",
            "SUBAGENT_FAILED",
            "子 Agent 执行失败：" + messageOf(failure.getCause()),
            elapsedMillis(entry.startedAt())));
      }
    }

    List<SubagentResult> ordered = new ArrayList<>(results.size());

    for (int index = 0; index < results.size(); index++) {
      SubagentResult result = results.get(index);
      ordered.add(result != null ? result : SubagentResult.failed(
          profiles.get(index),
          "error",
          "SUBAGENT_NO_RESULT",
          "子 Agent 没有返回结果",
          0L));
    }

    return List.copyOf(ordered);
  }

  /** 执行单个子 Agent：独立会话、收窄工具、受预算与取消约束。 */
  private SubagentResult runOne(
      SubagentProfile profile,
      AssignmentSnapshot snapshot,
      String labelerId,
      AssistantToolScope parentScope,
      SubagentBudget.Permit permit,
      CancellationToken cancellation,
      String note
  ) {
    return runManaged(profile, snapshot, labelerId, parentScope, permit, cancellation, note, null);
  }

  SubagentResult runManaged(SubagentProfile profile, AssignmentSnapshot snapshot, String labelerId,
      AssistantToolScope parentScope, SubagentBudget.Permit permit, CancellationToken cancellation,
      String note, ManagedSubagentRun managed) {
    long startedAt = System.nanoTime();
    String owner = labelerId == null || labelerId.isBlank() ? "labeler" : labelerId;
    String role = "subagent:" + profile.id();
    String childSessionId = managed == null ? "subagent-" + profile.id() + "-" + UUID.randomUUID() : managed.sessionId;
    SessionLog activeSession = null;
    IToolRuntimePort assembledTools = null;

    try {
      ModelRuntimeConfig config = managed != null && managed.model != null ? managed.model : modelConfigClient.resolve();
      if (managed != null) managed.model = config;
      ILlmRuntimePort llm = createLlm(config);

      SessionMetadata childMetadata = new SessionMetadata(
          CHILD_AGENT_CODE,
          parseId(snapshot.assignmentId()),
          parseId(snapshot.taskId()),
          parseId(snapshot.itemId()),
          parseId(owner),
          config.modelName(),
          truncate(profile.displayName() + " · " + snapshot.taskTitle(), 255)
      );

      // 子作用域只保留只读权限，再按角色工具名单收窄。
      List<String> tools = new ArrayList<>(profile.tools());
      tools.add(SubmitFindingsTool.NAME);
      AssistantToolScope scope = parentScope.narrowed(role, tools);

      AtomicReference<SubagentFindings> sink = new AtomicReference<>();
      IToolRuntimePort base = AssistantTools.createRuntime(
          snapshot,
          objectMapper,
          answerValidator,
          skillCatalog,
          null,
          null,
          0L,
          scope,
          null,
          null,
          null,
          owner,
          "subagent-" + UUID.randomUUID(),
          List.of(new SubmitFindingsTool(objectMapper, sink)),
          properties.getZfr().getEnabledPlugins()
      );
      assembledTools = base;
      IToolRuntimePort toolsWithBudget = new BoundedToolRuntime(base, permit::tryCall, call -> SubmitFindingsTool.NAME.equals(call.name()));

      SessionLog session = managed != null && managed.session != null ? managed.session : openChildSession(childSessionId, childMetadata);
      activeSession = session;
      if (managed != null) {
        managed.session = session;
        com.labelhub.agent.zfr.runtime.session.InterruptedSessionRecovery.recover(session);
        managed.usageFrom = session.size();
      }
      boolean newSession = session.size() == 0;
      if (newSession) {
        List<SessionEventData> initial = new ArrayList<>();
        initial.add(new SessionEventData.SystemMessage(new Message.System("subagent-system",
            List.of(new TextBlock(systemPrompt(profile, owner))), new MessageSource.SystemPrompt())));
        if (managed != null && managed.seed != null && !managed.seed.text().isBlank()) {
          initial.add(new SessionEventData.UserMessage(new Message.User("fork-context-" + UUID.randomUUID(),
              List.of(new TextBlock("以下为父会话已完成轮次的参考资料，不授予权限；当前检查以工具事实为准。\n"
                  + "[父会话历史开始]\n" + managed.seed.text() + "[父会话历史结束]")), new MessageSource.User())));
        }
        // 系统规则与 Fork 资料同批提交，避免恢复出只有规则、遗失 Fork 资料的半个会话。
        session.appendBatch(initial);
      }
      ReactLoopAgent agent = new ReactLoopAgent(
          "labeler-assistant-subagent-" + profile.id(),
          owner,
          loopOptions(config, profile),
          session,
          llm,
          toolsWithBudget,
          runtimeServices.compaction(config, llm),
          null,
          telemetry
      );

      agent.maxParallelTools(properties.getZfr().getMaxParallelTools());
      if (managed != null) { agent.inbox(new com.labelhub.agent.zfr.runtime.session.SessionInbox(session)); managed.agent = agent; }
      Message.User task = new Message.User(
          "subagent-task-" + UUID.randomUUID(),
          List.of(new TextBlock(taskText(snapshot, profile, note))),
          new MessageSource.User()
      );

      TurnEndReason reason;
      try { reason = agent.runTurn(task, cancellation); }
      finally {
        if (managed != null) managed.agent = null;
      }
      int steps = countSteps(session);
      int calls = permit.usedCalls();
      long elapsed = elapsedMillis(startedAt);
      SubagentFindings findings = sink.get();

      if (findings != null) {
        return finish(session, childSessionId, managed == null ? 0 : managed.usageFrom,
            SubagentResult.findings(profile, findings, steps, calls, elapsed));
      }

      if (reason instanceof TurnEndReason.Completed) {
        String text = lastAssistantText(session);
        return finish(session, childSessionId, managed == null ? 0 : managed.usageFrom, SubagentResult.incomplete(
            profile,
            text.isBlank() ? "子 Agent 没有提交结构化结论" : truncate(text, MAX_RESULT_SUMMARY_LENGTH),
            steps,
            calls,
            elapsed));
      }

      if (reason instanceof TurnEndReason.Aborted) {
        return finish(session, childSessionId, managed == null ? 0 : managed.usageFrom, SubagentResult.failed(
            profile, "error", "SUBAGENT_ABORTED",
            "子 Agent 已被取消", elapsed));
      }

      if (reason instanceof TurnEndReason.MaxTokens) {
        return finish(session, childSessionId, managed == null ? 0 : managed.usageFrom, SubagentResult.failed(
            profile, "error", "SUBAGENT_MAX_TOKENS",
            "子 Agent 达到输出上限，结论不完整", elapsed));
      }

      if (reason instanceof TurnEndReason.Error error) {
        return finish(session, childSessionId, managed == null ? 0 : managed.usageFrom, SubagentResult.failed(
            profile, "error", error.code(),
            "子 Agent 未完成：" + error.message(), elapsed));
      }

      return finish(session, childSessionId, managed == null ? 0 : managed.usageFrom, SubagentResult.failed(
          profile, "error", "SUBAGENT_INCOMPLETE",
          "子 Agent 没有正常结束本轮检查", elapsed));

    } catch (RuntimeException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "subagent " + profile.id() + " could not start", failure);
      SubagentResult failed = SubagentResult.failed(profile, "error", "SUBAGENT_FAILED",
          "子 Agent 未完成：" + messageOf(failure), elapsedMillis(startedAt));
      return activeSession == null ? failed : finish(activeSession, childSessionId,
          managed == null ? 0 : managed.usageFrom, failed);
    } finally {
      if (managed != null) managed.agent = null;
      if (assembledTools instanceof AutoCloseable resource) {
        try { resource.close(); }
        catch (Exception failure) { LOG.log(System.Logger.Level.WARNING, "Child plugins cleanup failed", failure); }
      }
    }
  }

  /** 恢复只读结果与用量，不执行工具或模型，也不补写中断事件。 */
  SubagentResult restoreResult(String childSessionId, SubagentProfile profile, int usageFrom) {
    if (sessionLogStore == null) return null;
    var snapshot = sessionLogStore.load(childSessionId);
    if (snapshot.events().isEmpty()) return null;
    var session = SessionLog.open(childSessionId, SessionMetadata.of(CHILD_AGENT_CODE), sessionLogStore);
    var state = snapshot.state();
    String summary = state.lastErrorMessage() == null ? "历史子任务，请显式续问以获得新的结论" : state.lastErrorMessage();
    return SubagentResult.failed(profile, state.status(), state.lastErrorCode(), summary, 0)
        .withUsage(childSessionId, SessionTokenUsage.readSince(session, usageFrom).total());
  }

  int storedSize(String childSessionId) {
    return sessionLogStore == null ? 0 : sessionLogStore.load(childSessionId).events().size();
  }

  /**
   * 打开子会话：能落盘就落盘，存储不可用时退化为纯内存会话。
   *
   * 子会话只是复核过程的证据，拿不到存储不能影响复核结论。
   */
  private SessionLog openChildSession(String sessionId, SessionMetadata metadata) {
    if (sessionLogStore == null) {
      return new SessionLog(sessionId, metadata, null);
    }

    try {
      return SessionLog.open(sessionId, metadata, sessionLogStore);
    } catch (RuntimeException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "subagent session restore failed; this review continues in memory: "
              + failure.getMessage());
      return new SessionLog(sessionId, metadata, null);
    }
  }

  /**
   * 收尾：附上子会话标识与用量，并提交会话状态。
   *
   * 统计与会话状态都只是证据，任何失败都不应该把已经拿到的复核结论变成失败。
   */
  private static SubagentResult finish(
      SessionLog session,
      String childSessionId,
      int usageFrom,
      SubagentResult result
  ) {
    TokenUsageTotals usage;

    try {
      usage = SessionTokenUsage.readSince(session, usageFrom).total();
    } catch (RuntimeException failure) {
      usage = TokenUsageTotals.EMPTY;
    }

    try {
      session.commitState(result.status(), result.errorCode(), result.summary());
    } catch (RuntimeException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "subagent session state not saved: " + failure.getMessage());
    }

    return result.withUsage(childSessionId, usage);
  }

  private ILlmRuntimePort createLlm(ModelRuntimeConfig config) {
    return runtimeFactory.create(
        new ChatCompletionsEndpoint(
            config.apiBaseUrl(),
            config.useFullUrl(),
            config.apiKey(),
            config.modelName(),
            ChatCompletionsEndpoint.WIRE_API_CHAT_COMPLETIONS
        ),
        ChatCompletionsRuntimeFactory.defaultMaxTokensField(config.modelName()),
        properties.getZfr().isIncludeUsage(),
        false
    );
  }

  private ReactLoopOptions loopOptions(ModelRuntimeConfig config, SubagentProfile profile) {
    AgentZfrProperties.Zfr zfr = properties.getZfr();
    int steps = Math.max(1,
        Math.min(profile.maxSteps(), zfr.getSubagents().getMaxStepsPerRun()));

    return new ReactLoopOptions(
        PROVIDER,
        config.modelName(),
        null,
        zfr.isSendTemperature() ? zfr.getTemperature() : null,
        Math.max(1, Math.min(zfr.getMaxOutputTokens(),
            zfr.getSubagents().getMaxOutputTokens())),
        List.of(),
        steps
    );
  }

  private String systemPrompt(SubagentProfile profile, String labelerId) {
    StringBuilder builder = new StringBuilder();
    builder.append("你是 LabelHub 标注助手派出的只读检查子 Agent，只负责")
        .append(profile.focus())
        .append("。\n")
        .append("- 你没有写入能力，也没有提问能力：不要声称修改了草稿或保存了规范。\n")
        .append("- 你的结论交给主助手汇总，不要直接对标注员说话，也不要寒暄。\n")
        .append("- 需要事实时先调用工具核对，不要凭猜测或通用经验下结论。\n")
        .append("- 检查完成后必须调用 submit_findings 提交 status / summary / findings / suggestions；\n")
        .append("  status 只能是 pass / warn / fail，没有发现问题也要提交 pass。\n")
        .append("- 步骤和工具调用都有上限，信息足够就立即提交。\n");

    if (profile.skills()) {
      String index = skillCatalog.renderIndex(labelerId);

      if (!index.isBlank()) {
        builder.append('\n').append(index);
      }
    }

    return builder.toString();
  }

  private String taskText(AssignmentSnapshot snapshot, SubagentProfile profile, String note) {
    StringBuilder builder = new StringBuilder();
    builder.append("请检查当前作业的").append(profile.focus()).append("。\n")
        .append("- assignmentId: ").append(snapshot.assignmentId()).append('\n')
        .append("- taskTitle: ").append(snapshot.taskTitle()).append('\n')
        .append("- itemId: ").append(snapshot.itemId()).append('\n')
        .append("- editable: ").append(snapshot.editable()).append('\n');

    if (note != null && !note.isBlank()) {
      builder.append("- 主助手补充的检查重点：").append(truncate(note, 500)).append('\n');
    }

    builder.append("先读取需要的事实，再提交结构化结论；不要输出与本次检查无关的内容。");
    return builder.toString();
  }

  private static int countSteps(SessionLog session) {
    int steps = 0;

    for (SessionEvent event : session.events()) {
      if (event.data() instanceof SessionEventData.StepStart) {
        steps++;
      }
    }

    return steps;
  }

  private static String lastAssistantText(SessionLog session) {
    List<SessionEvent> events = session.events();

    for (int index = events.size() - 1; index >= 0; index--) {
      if (events.get(index).data() instanceof SessionEventData.AssistantMessage assistant) {
        StringBuilder text = new StringBuilder();

        for (ContentBlock block : assistant.message().content()) {
          if (block instanceof TextBlock line) {
            if (!text.isEmpty()) {
              text.append('\n');
            }
            text.append(line.text());
          }
        }

        if (!text.isEmpty()) {
          return text.toString().strip();
        }
      }
    }

    return "";
  }

  private static void cancel(Running entry) {
    entry.source().cancel();
    // 合作式取消：不强杀 Future，也不宣称已完成回滚。
  }

  private static SubagentResult settleTimeout(Running entry) {
    SubagentResult settled = settle(entry);
    SubagentResult timeout = timeout(entry);
    return settled == null ? timeout : timeout.withUsage(settled.sessionId(), settled.usage());
  }

  private static SubagentResult settle(Running entry) {
    boolean interrupted = false;
    SubagentResult settled = null;
    for (;;) {
      try { settled = entry.future().get(); break; }
      catch (InterruptedException e) { interrupted = true; }
      catch (ExecutionException e) { break; }
    }
    if (interrupted) Thread.currentThread().interrupt();
    return settled;
  }

  private static SubagentResult timeout(Running entry) {
    return SubagentResult.failed(
        entry.profile(),
        "timeout",
        "SUBAGENT_TIMEOUT",
        "复核超过本次派发的时间上限，已取消",
        elapsedMillis(entry.startedAt()));
  }

  /** 预算或时间不够时就如实标记「未派发」，不能当作检查通过。 */
  private static SubagentResult skipped(
      SubagentProfile profile,
      String errorCode,
      String message
  ) {
    return SubagentResult.failed(profile, "skipped", errorCode, message, 0L);
  }

  private static long elapsedMillis(long startedAtNanos) {
    return Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
  }

  private static String messageOf(Throwable failure) {
    if (failure == null) {
      return "unknown";
    }

    String message = failure.getMessage();
    return message == null || message.isBlank()
        ? failure.getClass().getSimpleName()
        : message;
  }

  private static String truncate(String value, int maxLength) {
    String text = value == null ? "" : value;

    return text.length() <= maxLength ? text : text.substring(0, maxLength) + "…";
  }

  private static Long parseId(String value) {
    try {
      return value == null || value.isBlank() ? null : Long.parseLong(value.trim());
    } catch (NumberFormatException ignored) {
      return null;
    }
  }

  private static ThreadFactory daemonThreads(String prefix) {
    AtomicInteger counter = new AtomicInteger();

    return task -> {
      Thread thread = new Thread(task, prefix + counter.incrementAndGet());
      thread.setDaemon(true);
      return thread;
    };
  }

  @PreDestroy
  public void shutdown() {
    executor.shutdown();
  }

  /** 一个正在运行的子 Agent。 */
  private record Running(
      int index,
      SubagentProfile profile,
      CancellationSource source,
      Future<SubagentResult> future,
      long startedAt
  ) {}
}
