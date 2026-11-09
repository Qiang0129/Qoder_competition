package com.labelhub.agent.zfr.infrastructure.llm;

import java.util.Objects;
import java.util.Optional;

/**
 * 从 SSE 文本行中提取完整事件的数据。
 *
 * 每次 HTTP 响应创建一个实例，由同一个读取线程依次调用。
 * 输入行不包含行尾换行符；本类只提取 data 字段，不解析 JSON，
 * 也不判断 [DONE] 的业务含义。
 */
public final class ChatCompletionsSseDecoder {

  /** 当前事件已经收到的数据。 */
  private final StringBuilder data = new StringBuilder();

  /** 区分“没有 data 字段”和“data 字段内容为空”。 */
  private boolean hasData;

  /** 是否正在读取整个响应的第一行。 */
  private boolean firstLine = true;

  /** 响应体是否已经读取结束。 */
  private boolean ended;

  /**
   * 接收一行 SSE 文本。
   *
   * @return 只有遇到事件分隔空行且当前事件包含 data 字段时才返回完整数据
   */
  public Optional<String> acceptLine(String line) {
    Objects.requireNonNull(line, "line");

    if (ended) {
      throw new IllegalStateException("Cannot accept lines after end of input");
    }

    // UTF-8 文本流开头可能包含 BOM，只处理第一行。
    if (firstLine) {
      firstLine = false;

      if (line.startsWith("\uFEFF")) {
        line = line.substring(1);
      }
    }

    // 空行代表当前事件结束。
    if (line.isEmpty()) {
      return dispatch();
    }

    // 冒号开头是注释，也常被服务端用于心跳。
    if (line.startsWith(":")) {
      return Optional.empty();
    }

    int colon = line.indexOf(':');
    String field = colon < 0 ? line : line.substring(0, colon);
    String value = colon < 0 ? "" : line.substring(colon + 1);

    // SSE 规则：冒号后最多移除一个空格，不能直接 trim()。
    if (value.startsWith(" ")) {
      value = value.substring(1);
    }

    if ("data".equals(field)) {
      // 同一个事件可以包含多个 data 行，用换行连接。
      if (hasData) {
        data.append('\n');
      }

      data.append(value);
      hasData = true;
    }

    // 本层只关心 data，忽略 event、id、retry 等字段。
    return Optional.empty();
  }

  /**
   * 响应体读取到 EOF 时调用。
   * 未被空行结束的数据不能当作完整事件，直接丢弃。
   */
  public void endOfInput() {
    ended = true;
    data.setLength(0);
    hasData = false;
  }

  private Optional<String> dispatch() {
    if (!hasData) {
      return Optional.empty();
    }

    String eventData = data.toString();

    data.setLength(0);
    hasData = false;

    return Optional.of(eventData);
  }
}
