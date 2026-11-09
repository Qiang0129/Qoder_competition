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
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionLog;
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
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * AI 标注助手的 ReAct 版实现。
 *
 * 一轮请求 = 一条新的 SessionLog + 一次 runTurn：
 * 模型通过工具读取作业快照，最终回答以 SSE delta 事件实时返回。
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

  public LabelerAssistantReActService(
      ObjectMapper objectMapper,
      AgentZfrProperties properties,
      ChatCompletionsRuntimeFactory runtimeFactory,
      BackendModelConfigClient modelConfigClient,
      PromptTemplateLoader promptTemplateLoader,
      AssistantAnswerValidator answerValidator
  ) {
    this.objectMapper = objectMapper;
    this.properties = properties;
    this.runtimeFactory = runtimeFactory;
    this.modelConfigClient = modelConfigClient;
    this.promptTemplateLoader = promptTemplateLoader;
    this.answerValidator = answerValidator;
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

    SessionLog session = new SessionLog(
        "labeler-assistant-" + snapshot.assignmentId() + "-" + UUID.randomUUID()
    );
    session.append(new SessionEventData.SystemMessage(new Message.System(
        "system-prompt",
        List.of(new TextBlock(promptTemplateLoader.render(PROMPT_FILE, snapshot))),
        new MessageSource.SystemPrompt()
    )));
    seedHistory(session, history, config.modelName());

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
    finish(reason, answerLength.get(), sink);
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
