package com.labelhub.agent.zfr.config;

import com.labelhub.agent.zfr.runtime.session.SessionStoreFailures;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;

/**
 * 启动时自检会话库，让配置错误在启动日志里就暴露。
 *
 * agent_zfr 允许数据库不可达时启动（{@code initializationFailTimeout = -1}），
 * 否则连接失败只会在标注员第一次提问时以 “session restore failed” 出现，
 * 表现为「聊完就丢历史」，很难判断是代码问题还是配置问题。
 *
 * 自检只读：连一次库并探一下 agent_sessions 是否存在，失败只打日志、不阻断启动。
 */
class SessionStoreHealthCheck implements ApplicationRunner {

  private static final System.Logger LOG =
      System.getLogger(SessionStoreHealthCheck.class.getName());

  private final DataSource dataSource;
  private final AgentZfrProperties.Session session;

  SessionStoreHealthCheck(DataSource dataSource, AgentZfrProperties.Session session) {
    this.dataSource = dataSource;
    this.session = session;
  }

  @Override
  public void run(ApplicationArguments args) {
    String target = session.getUrl()
        + " (user=" + session.getUsername()
        + ", password=" + (isBlank(session.getPassword()) ? "<empty>" : "***") + ")";

    try (Connection connection = dataSource.getConnection();
        Statement statement = connection.createStatement()) {
      statement.executeQuery("SELECT 1 FROM agent_sessions LIMIT 1").close();
      LOG.log(System.Logger.Level.INFO, "assistant session store ready: " + target);
    } catch (SQLException failure) {
      String cause = SessionStoreFailures.describe(failure);
      LOG.log(System.Logger.Level.ERROR,
          "assistant session store unavailable: " + target + "; "
              + hint(cause)
              + "；对话仍可回答，但历史不会保存。cause: " + cause);
    }
  }

  /** 按失败类型给出下一步动作，避免只看到 “Failed to obtain JDBC Connection”。 */
  private String hint(String cause) {
    if (cause.contains("agent_sessions")) {
      return "agent_sessions 表缺失，请先在 labelhub 库执行 V26__agent_sessions.sql";
    }
    if (isBlank(session.getPassword())) {
      return "密码为空：请设置 LABELHUB_DB_PASSWORD（与 backend 同一个值），"
          + "或单独设置 LABELHUB_ZFR_DB_PASSWORD";
    }
    return "请确认 LABELHUB_ZFR_DB_URL / USERNAME / PASSWORD "
        + "指向 backend 使用的同一个 labelhub 库";
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }
}
