package com.labelhub.agent.zfr.runtime.session;

import java.util.Objects;

/**
 * 一轮任务结束的原因。
 */
public sealed interface TurnEndReason
    permits TurnEndReason.Completed,
            TurnEndReason.Aborted,
            TurnEndReason.Error,
            TurnEndReason.MaxTokens,
            TurnEndReason.Interrupted {

  String kind();

  /** 正常完成。 */
  record Completed() implements TurnEndReason {

    @Override
    public String kind() {
      return "completed";
    }
  }

  /**
   * 主动取消。
   *
   * @param cause  取消来源
   * @param detail 补充说明，没有时传空字符串
   */
  record Aborted(CancelCause cause, String detail) implements TurnEndReason {

    public Aborted {
      Objects.requireNonNull(cause, "cause");
      Objects.requireNonNull(detail, "detail");
    }

    @Override
    public String kind() {
      return "aborted";
    }
  }

  /**
   * 执行失败。
   *
   * @param code    稳定的错误分类，例如 AUTH、RATE_LIMIT、UNKNOWN
   * @param message 错误说明
   */
  record Error(String code, String message) implements TurnEndReason {

    public Error {
      Objects.requireNonNull(code, "code");
      Objects.requireNonNull(message, "message");

      if (code.isBlank()) {
        throw new IllegalArgumentException("code must not be blank");
      }
    }

    @Override
    public String kind() {
      return "error";
    }
  }

  /**
   * 服务重启或进程退出导致本轮未正常收尾，由恢复流程补记。
   *
   * 与 Aborted 区分：中断不是被调用方取消，而是运行环境消失。
   *
   * @param detail 恢复说明
   */
  record Interrupted(String detail) implements TurnEndReason {

    public Interrupted {
      Objects.requireNonNull(detail, "detail");
    }

    @Override
    public String kind() {
      return "interrupted";
    }
  }

  /** 本轮至少有一个步骤触及模型输出 token 上限。 */
  record MaxTokens() implements TurnEndReason {

    @Override
    public String kind() {
      return "max-tokens";
    }
  }

  /** 主动取消的来源。 */
  enum CancelCause {

    /** 用户点击停止或断开连接。 */
    USER,

    /** 父级流程取消，例如 backend 中止代理。 */
    PARENT,

    /** 服务关闭。 */
    DISPOSED
  }
}
