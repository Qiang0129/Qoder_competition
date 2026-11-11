package com.labelhub.agent.zfr.runtime.session;

/**
 * 把 Hikari / JDBC 的多层异常压成一行可读信息。
 *
 * 连接失败时外层通常只有 “Failed to obtain JDBC Connection”，
 * 真正的原因（如 Access denied）藏在最内层 cause，日志里必须带出来才能定位。
 */
public final class SessionStoreFailures {

  private SessionStoreFailures() {}

  public static String describe(Throwable failure) {
    if (failure == null) {
      return "unknown";
    }

    Throwable root = failure;
    while (root.getCause() != null && root.getCause() != root) {
      root = root.getCause();
    }

    String message = failure.getMessage();
    String rootMessage = root.getMessage();

    if (rootMessage == null || rootMessage.isBlank()) {
      return message == null ? root.getClass().getSimpleName() : message;
    }

    if (rootMessage.equals(message) || root == failure) {
      return rootMessage;
    }

    return (message == null ? failure.getClass().getSimpleName() : message)
        + " (cause: " + rootMessage + ")";
  }
}
