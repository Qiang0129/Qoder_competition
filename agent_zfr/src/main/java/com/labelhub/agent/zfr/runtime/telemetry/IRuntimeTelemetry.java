package com.labelhub.agent.zfr.runtime.telemetry;

import com.labelhub.agent.zfr.runtime.llm.TokenUsage;
import java.util.Map;

/**
 * 运行观察端口。
 *
 * 领域层只依赖这个接口，不直接引用 OpenTelemetry SDK：关闭采集时装配无操作实现，
 * 导出失败也不能改变对话、持久化或取消的结果。
 *
 * 父操作显式传递而不是读取线程本地 Span：子 Agent、摘要请求和工具执行
 * 可能跨线程，隐式上下文会把不同会话串到一起。
 */
public interface IRuntimeTelemetry {

  /** 一次可观察的操作；spanName 同时作为指标维度。 */
  enum Kind {
    TURN("agent.turn"),
    STEP("agent.step"),
    MODEL("model.request"),
    COMPACTION("context.compaction"),
    TOOL("tool.invoke");

    private final String spanName;

    Kind(String spanName) {
      this.spanName = spanName;
    }

    public String spanName() {
      return spanName;
    }
  }

  /** 开始一次操作；parent 为 null 表示独立链路。 */
  Operation start(Kind kind, Operation parent, Map<String, Object> attributes);

  /** 一次操作的句柄；每个操作只结束一次。 */
  interface Operation {

    /** 链路标识；未启用采集时返回空串。 */
    default String traceId() {
      return "";
    }

    void attribute(String name, Object value);

    /** 首个可展示输出增量；不是首个网络字节。 */
    void firstOutput();

    /** 用量是累计快照，后一次替换前一次；未知时不填零。 */
    void usage(TokenUsage usage);

    /** 只传分类码，不传异常正文、消息或工具参数。 */
    void finish(String outcome, String errorType);
  }

  Operation NONE = new Operation() {
    @Override
    public void attribute(String name, Object value) {
      // 关闭采集时不做任何事。
    }

    @Override
    public void firstOutput() {
      // 关闭采集时不做任何事。
    }

    @Override
    public void usage(TokenUsage usage) {
      // 关闭采集时不做任何事。
    }

    @Override
    public void finish(String outcome, String errorType) {
      // 关闭采集时不做任何事。
    }
  };

  IRuntimeTelemetry NOOP = (kind, parent, attributes) -> NONE;
}
