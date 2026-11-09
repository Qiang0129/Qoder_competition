package com.labelhub.agent.zfr.infrastructure.llm;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.labelhub.agent.zfr.runtime.llm.FinishReason;
import com.labelhub.agent.zfr.runtime.llm.LlmFailure;
import com.labelhub.agent.zfr.runtime.llm.ReasoningBlock;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.llm.TokenUsage;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 将 Chat Completions 的流式事件转换为内部 StreamChunk。
 *
 * 每次模型请求创建一个实例，由同一个消费线程依次调用。
 * 当前支持单个 choice、文本、refusal 文本、reasoning_content 扩展和 function 工具。
 * 不负责 HTTP、取消订阅或执行工具。
 */
public final class ChatCompletionsStreamDecoder {

  /** 读取一条事件中的 JSON。 */
  private final ObjectReader jsonReader;

  /** 转换 token 用量。 */
  private final ChatCompletionsUsageDecoder usageDecoder;

  /** 转换结束原因。 */
  private final ChatCompletionsFinishReasonDecoder finishReasonDecoder;

  private final ChatCompletionsErrorDecoder errorDecoder;

  /** 服务端工具调用下标 → 该调用的组装状态，保留首次出现顺序。 */
  private final Map<Integer, ToolCallState> toolCalls = new LinkedHashMap<>();

  /** 分配内部内容块编号，文本、思考、工具调用共用。 */
  private int nextBlockIndex;

  /** 普通文本块的内部编号，尚未出现时为 null。 */
  private Integer textIndex;

  /** 思考内容块的内部编号，尚未出现时为 null。 */
  private Integer reasoningIndex;

  /** 保存完整内容，用于最终输出 BlockEnd。 */
  private final StringBuilder text = new StringBuilder();
  private final StringBuilder reasoning = new StringBuilder();

  /** 已收到但尚未发送的结束原因。 */
  private FinishReason pendingFinish;

  /** 已解析的用量，未报告或无法转换时为 null。 */
  private TokenUsage usage;

  /** 是否已经输出最终 Finish。 */
  private boolean finished;

  /** 解析失败后不允许继续使用部分更新的状态。 */
  private boolean failed;

  public ChatCompletionsStreamDecoder(
      ObjectMapper objectMapper,
      ChatCompletionsUsageDecoder usageDecoder,
      ChatCompletionsFinishReasonDecoder finishReasonDecoder
  ) {
    Objects.requireNonNull(objectMapper, "objectMapper");

    // 使用独立配置，不修改外部共用的 ObjectMapper。
    this.jsonReader = objectMapper.copy()
        .reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    this.errorDecoder = new ChatCompletionsErrorDecoder(objectMapper);

    this.usageDecoder = Objects.requireNonNull(usageDecoder, "usageDecoder");
    this.finishReasonDecoder = Objects.requireNonNull(
        finishReasonDecoder, "finishReasonDecoder"
    );
  }

  /**
   * 接收一条完整的 SSE data，而不是原始 data: 文本行。
   * 一条事件可能产生多个内部分片，返回列表不可修改。
   *
   * 协议异常直接抛出，调用方应终止本次响应，不能继续使用此实例。
   */
  public List<StreamChunk> acceptData(String data) {
    Objects.requireNonNull(data, "data");
    ensureOpen();

    try {
      if ("[DONE]".equals(data.strip())) {
        if (pendingFinish == null) {
          throw malformed("[DONE] arrived without finish_reason");
        }
        return finish(pendingFinish);
      }

      JsonNode event = readObject(data);
      JsonNode error = event.get("error");
      if (present(error)) {
        requireObject(error, "error");
        return finish(new FinishReason.Error(errorDecoder.decodeStreamingFailure(event)));
      }

      JsonNode choices = event.get("choices");
      if (choices == null || !choices.isArray() || choices.size() > 1) {
        throw malformed("expected an array containing at most one choice");
      }

      JsonNode rawUsage = event.get("usage");
      if (present(rawUsage)) {
        // 保留最新快照；没有足够明细时不伪造用量。
        usage = usageDecoder.decode(rawUsage).orElse(null);
      }

      if (choices.isEmpty()) {
        // 只报告 usage 的收尾事件，不产生内容分片。
        if (!present(rawUsage)) {
          throw malformed("empty choices without usage");
        }
        return List.of();
      }

      if (pendingFinish != null) {
        throw malformed("choice arrived after finish_reason");
      }

      JsonNode choice = choices.get(0);
      requireObject(choice, "choice");
      if (indexOf(choice, "index") != 0) {
        throw malformed("only choice index 0 is supported");
      }

      String rawFinish = optionalString(choice, "finish_reason");
      JsonNode delta = choice.get("delta");
      List<StreamChunk> chunks = new ArrayList<>();

      if (present(delta)) {
        decodeDelta(delta, chunks);
      } else if (rawFinish == null) {
        throw malformed("choice has neither delta nor finish_reason");
      }

      if (rawFinish != null) {
        // 这里只记录原因，后面还可能收到 usage。
        pendingFinish = finishReasonDecoder.decode(rawFinish);
      }

      return List.copyOf(chunks);
    } catch (RuntimeException failure) {
      failed = true;
      throw failure;
    }
  }

  /** 供 HTTP 读取器判断是否应停止读取响应体。 */
  public boolean hasFinished() {
    return finished;
  }

  /**
   * 响应体读到 EOF 时调用。连接结束不能替代协议结束标记。
   * 显式的服务端 error 事件也会正常完成内部错误收尾。
   */
  public void endOfInput() {
    if (failed) {
      throw new IllegalStateException("Stream decoder has already failed");
    }
    if (!finished) {
      failed = true;
      throw malformed("stream ended before [DONE]");
    }
  }

  private void decodeDelta(JsonNode delta, List<StreamChunk> chunks) {
    requireObject(delta, "delta");

    String role = optionalString(delta, "role");
    if (role != null && !"assistant".equals(role)) {
      throw malformed("expected assistant role");
    }
    if (present(delta.get("function_call"))) {
      throw malformed("legacy function_call deltas are not supported");
    }
    if (present(delta.get("audio"))) {
      throw malformed("audio deltas are not supported");
    }

    // reasoning_content 是兼容服务的扩展字段，不是通用标准字段。
    appendText(optionalString(delta, "reasoning_content"), true, chunks);
    appendText(optionalString(delta, "content"), false, chunks);
    // 内部没有独立 refusal 块，将拒绝说明作为可显示文本保留。
    appendText(optionalString(delta, "refusal"), false, chunks);

    JsonNode calls = delta.get("tool_calls");
    if (present(calls)) {
      if (!calls.isArray()) {
        throw malformed("tool_calls must be an array");
      }
      for (JsonNode call : calls) {
        decodeToolCall(call, chunks);
      }
    }
  }

  private void appendText(String value, boolean isReasoning, List<StreamChunk> chunks) {
    if (value == null || value.isEmpty()) {
      return;
    }

    if (isReasoning) {
      if (reasoningIndex == null) {
        reasoningIndex = nextBlockIndex++;
        chunks.add(new StreamChunk.BlockStart(reasoningIndex, "reasoning"));
      }
      reasoning.append(value);
      chunks.add(new StreamChunk.ReasoningDelta(reasoningIndex, value));
    } else {
      if (textIndex == null) {
        textIndex = nextBlockIndex++;
        chunks.add(new StreamChunk.BlockStart(textIndex, "text"));
      }
      text.append(value);
      chunks.add(new StreamChunk.TextDelta(textIndex, value));
    }
  }

  private void decodeToolCall(JsonNode call, List<StreamChunk> chunks) {
    requireObject(call, "tool call");
    int wireIndex = indexOf(call, "index");
    String type = optionalString(call, "type");
    if (type != null && !"function".equals(type)) {
      throw malformed("only function tool calls are supported");
    }

    ToolCallState state = toolCalls.get(wireIndex);
    if (state == null) {
      state = new ToolCallState(nextBlockIndex++);
      toolCalls.put(wireIndex, state);
      // 先保留首次出现的顺序，身份字段晚到时再发送参数。
      chunks.add(new StreamChunk.BlockStart(state.blockIndex, "tool-call"));
    }

    String id = optionalString(call, "id");
    if (id != null) {
      if (id.isBlank() || (state.id != null && !state.id.equals(id))) {
        throw malformed("tool call id is blank or changed");
      }
      state.id = id;
    }

    JsonNode function = call.get("function");
    if (present(function)) {
      requireObject(function, "function");
      String name = optionalString(function, "name");
      String arguments = optionalString(function, "arguments");
      if (name != null) {
        state.name.append(name);
      }
      if (arguments != null) {
        state.arguments.append(arguments);
      }
    }

    flushToolCall(state, chunks);
  }

  private void flushToolCall(ToolCallState state, List<StreamChunk> chunks) {
    String name = state.name.toString();
    if (state.id == null || name.isBlank()) {
      return;
    }

    String nameUpdate = name.equals(state.emittedName) ? null : name;
    String argumentsDelta = state.arguments.substring(state.emittedArgumentsLength);
    if (nameUpdate == null && argumentsDelta.isEmpty()) {
      return;
    }

    chunks.add(new StreamChunk.ToolCallDelta(
        state.blockIndex,
        state.id,
        nameUpdate,
        argumentsDelta
    ));
    state.emittedName = name;
    state.emittedArgumentsLength = state.arguments.length();
  }

  private List<StreamChunk> finish(FinishReason reason) {
    if (reason instanceof FinishReason.Stop && nextBlockIndex == 0) {
      reason = new FinishReason.Error(new LlmFailure(
          "EMPTY_RESPONSE", "Provider returned no content"
      ));
    } else if (reason instanceof FinishReason.ToolCalls && toolCalls.isEmpty()) {
      reason = new FinishReason.Error(new LlmFailure(
          "EMPTY_TOOL_CALLS", "Provider reported tool_calls without tool calls"
      ));
    }

    List<StreamChunk> chunks = new ArrayList<>();
    List<StreamChunk.BlockEnd> endings = new ArrayList<>();

    if (textIndex != null) {
      endings.add(new StreamChunk.BlockEnd(textIndex, new TextBlock(text.toString())));
    }
    if (reasoningIndex != null) {
      endings.add(new StreamChunk.BlockEnd(
          reasoningIndex, new ReasoningBlock(reasoning.toString())
      ));
    }

    // 截断或失败时不构造可执行工具结果，保留文本用于展示或中断记录。
    if (reason instanceof FinishReason.Stop || reason instanceof FinishReason.ToolCalls) {
      Set<String> ids = new HashSet<>();
      for (ToolCallState state : toolCalls.values()) {
        if (state.id == null || state.name.toString().isBlank()) {
          throw malformed("tool call is missing id or name");
        }
        if (!ids.add(state.id)) {
          throw malformed("duplicate tool call id");
        }

        flushToolCall(state, chunks);
        // 参数保留原始字符串，由工具运行时统一解析和校验。
        endings.add(new StreamChunk.BlockEnd(state.blockIndex, new ToolCallBlock(
            state.id, state.name.toString(), state.arguments.toString()
        )));
      }
    }

    endings.sort(Comparator.comparingInt(StreamChunk.BlockEnd::index));
    chunks.addAll(endings);
    if (usage != null) {
      chunks.add(new StreamChunk.Usage(usage));
    }
    chunks.add(new StreamChunk.Finish(reason));

    List<StreamChunk> result = List.copyOf(chunks);
    finished = true;
    return result;
  }

  private JsonNode readObject(String data) {
    try {
      JsonNode node = jsonReader.readTree(data);
      requireObject(node, "event");
      return node;
    } catch (JsonProcessingException failure) {
      throw new IllegalArgumentException(
          "Malformed Chat Completions stream: invalid event JSON", failure
      );
    }
  }

  private void ensureOpen() {
    if (finished || failed) {
      throw new IllegalStateException("Stream decoder is already finished or failed");
    }
  }

  private static boolean present(JsonNode value) {
    return value != null && !value.isNull() && !value.isMissingNode();
  }

  private static void requireObject(JsonNode value, String name) {
    if (value == null || !value.isObject()) {
      throw malformed(name + " must be a JSON object");
    }
  }

  private static String optionalString(JsonNode parent, String field) {
    JsonNode value = parent.get(field);
    if (!present(value)) {
      return null;
    }
    if (!value.isTextual()) {
      throw malformed(field + " must be a string");
    }
    return value.textValue();
  }

  private static int indexOf(JsonNode parent, String field) {
    JsonNode value = parent.get(field);
    if (value == null || !value.isIntegralNumber()
        || !value.canConvertToInt() || value.intValue() < 0) {
      throw malformed(field + " must be a non-negative integer");
    }
    return value.intValue();
  }

  private static IllegalArgumentException malformed(String detail) {
    return new IllegalArgumentException("Malformed Chat Completions stream: " + detail);
  }

  /** 一次工具调用跨多个事件时，需要保留的状态。 */
  private static final class ToolCallState {

    /** 本项目内部的内容块编号。 */
    private final int blockIndex;

    /** 工具调用 ID，后续分片可能不再提供。 */
    private String id;

    /** 累积工具名称。 */
    private final StringBuilder name = new StringBuilder();

    /** 累积工具参数 JSON 字符串。 */
    private final StringBuilder arguments = new StringBuilder();

    /** 已向下游发送了多少个参数字符，避免重复发送。 */
    private int emittedArgumentsLength;

    /** 上次向下游发送的工具名称。 */
    private String emittedName;

    private ToolCallState(int blockIndex) {
      this.blockIndex = blockIndex;
    }
  }
}
