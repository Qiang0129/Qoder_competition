package com.labelhub.agent.zfr.assistant;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.model.AssistantChatRequest;
import com.labelhub.agent.zfr.assistant.model.ModelRuntimeConfig;
import com.labelhub.agent.zfr.assistant.tool.AssistantTools;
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
import com.labelhub.agent.zfr.runtime.context.ContextBudget;
import com.labelhub.agent.zfr.runtime.context.ContextCompactor;
import com.labelhub.agent.zfr.runtime.context.TokenEstimator;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.session.ISessionLogStore;
import com.labelhub.agent.zfr.runtime.session.InterruptedSessionRecovery;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
import com.labelhub.agent.zfr.runtime.session.SessionMetadata;
import com.labelhub.agent.zfr.runtime.session.SessionState;
import com.labelhub.agent.zfr.runtime.session.SessionStoreFailures;
import com.labelhub.agent.zfr.runtime.session.TurnEndReason;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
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
  private static final double COMPACTION_TRIGGER_RATIO = 0.8;

  private final ObjectMapper objectMapper;
  private final AgentZfrProperties properties;
  private final ChatCompletionsRuntimeFactory runtimeFactory;
  private final BackendModelConfigClient modelConfigClient;
  private final PromptTemplateLoader promptTemplateLoader;
  private final AssistantAnswerValidator answerValidator;

  /** 未配置会话存储时为 null，此时每轮新建内存日志。 */
  private final ISessionLogStore sessionLogStore;

  public LabelerAssistantReActService(
      ObjectMapper objectMapper,
      AgentZfrProperties properties,
      ChatCompletionsRuntimeFactory runtimeFactory,
      BackendModelConfigClient modelConfigClient,
      PromptTemplateLoader promptTemplateLoader,
      AssistantAnswerValidator answerValidator,
      ObjectProvider<ISessionLogStore> sessionLogStores
  ) {
    this.objectMapper = objectMapper;
    this.properties = properties;
    this.runtimeFactory = runtimeFactory;
    this.modelConfigClient = modelConfigClient;
    this.promptTemplateLoader = promptTemplateLoader;
    this.answerValidator = answerValidator;
    this.sessionLogStore = sessionLogStores.getIfAvailable();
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
    String question = normalizeQuestion(request.question());
    List<AssistantChatRequest.HistoryItem> history = normalizeHistory(request.history());
    AssignmentSnapshot snapshot = AssignmentSnapshot.from(request);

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
          List.of(new TextBlock(promptTemplateLoader.render(PROMPT_FILE))),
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

    IToolRuntimePort tools = AssistantTools.createRuntime(snapshot, objectMapper, answerValidator);

    ReactLoopAgent agent = new ReactLoopAgent(
        "labeler-assistant",
        blankToDefault(request.labelerId(), "labeler"),
        loopOptions(config),
        session,
        llm,
        tools,
        compactor()
    );

    AtomicInteger answerLength = new AtomicInteger();
    ReactLoopListener listener = new ReactLoopListener() {
      @Override
      public void onChunk(long turn, long step, StreamChunk chunk) {
        if (chunk instanceof StreamChunk.TextDelta delta) {
          answerLength.addAndGet(delta.text().length());
          sink.delta(delta.text());
        }
      }
    };

    Message.User userMessage = new Message.User(
        "user-" + UUID.randomUUID(),
        List.of(new TextBlock(question)),
        new MessageSource.User()
    );

    TurnEndReason reason = agent.runTurn(userMessage, cancellation.token(), listener);
    commitSessionState(session, reason);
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

  private ContextCompactor compactor() {
    AgentZfrProperties.Zfr zfr = properties.getZfr();

    ContextBudget budget = new ContextBudget(
        zfr.getContextWindowTokens(),
        zfr.getMaxOutputTokens(),
        COMPACTION_TRIGGER_RATIO
    );

    return new ContextCompactor(budget, new TokenEstimator());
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

  /** 把本轮事件写成前端已有的 SSE 协议：meta / delta / done / error。 */
  private static final class SseSink {

    private final Writer writer;
    private final CancellationSource cancellation;
    private boolean broken;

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

    private void done() {
      event("done", "DONE");
    }

    private void error(String code) {
      event("error", code == null || code.isBlank() ? "ASSISTANT_FAILED" : code);
    }

    private void event(String event, String data) {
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
