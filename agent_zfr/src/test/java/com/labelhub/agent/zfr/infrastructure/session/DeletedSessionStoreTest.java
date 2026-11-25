package com.labelhub.agent.zfr.infrastructure.session;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.runtime.llm.Message;
import com.labelhub.agent.zfr.runtime.llm.MessageSource;
import com.labelhub.agent.zfr.runtime.llm.TextBlock;
import com.labelhub.agent.zfr.runtime.session.SessionEvent;
import com.labelhub.agent.zfr.runtime.session.SessionEventData;
import com.labelhub.agent.zfr.runtime.session.SessionMetadata;
import com.labelhub.agent.zfr.runtime.session.SessionRevisionConflictException;
import com.labelhub.agent.zfr.runtime.session.SessionState;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.transaction.support.TransactionTemplate;

/** 使用连接内临时表验证迟到的 Agent 写入不会恢复被用户删除的会话。 */
@EnabledIfEnvironmentVariable(named = "LABELHUB_CONVERSATION_TEST_JDBC_URL", matches = ".+")
class DeletedSessionStoreTest {
  private SingleConnectionDataSource dataSource;
  private JdbcTemplate jdbc;
  private JdbcSessionLogStore store;

  @BeforeEach
  void setUp() throws Exception {
    dataSource = new SingleConnectionDataSource(DriverManager.getConnection(
        System.getenv("LABELHUB_CONVERSATION_TEST_JDBC_URL"), "root",
        System.getenv().getOrDefault("LABELHUB_CONVERSATION_TEST_DB_PASSWORD", "")), true);
    jdbc = new JdbcTemplate(dataSource);
    jdbc.execute("""
        CREATE TEMPORARY TABLE agent_sessions (
          id BIGINT PRIMARY KEY AUTO_INCREMENT, session_key VARCHAR(128) UNIQUE,
          agent_code VARCHAR(64), assignment_id BIGINT NULL, task_id BIGINT NULL, item_id BIGINT NULL,
          labeler_id BIGINT NULL, status VARCHAR(32), revision INT DEFAULT 0, turn_count INT DEFAULT 0,
          current_turn INT DEFAULT 0, model_name VARCHAR(128), title VARCHAR(255),
          last_event_at DATETIME NULL, last_message_preview TEXT, finished_at DATETIME NULL,
          visible_from_seq INT DEFAULT 0, compaction_summary TEXT, prune_json JSON,
          compacted_at DATETIME NULL, last_error_code VARCHAR(64), last_error_message TEXT)
        """);
    jdbc.execute("""
        CREATE TEMPORARY TABLE agent_session_events (
          session_id BIGINT, seq INT, event_type VARCHAR(64), turn_no INT NULL, step_no INT NULL,
          payload_json JSON, payload_chars INT, created_at DATETIME DEFAULT CURRENT_TIMESTAMP)
        """);
    jdbc.update("INSERT INTO agent_sessions(session_key,agent_code,status) VALUES ('deleted','labeler-assistant','deleted')");
    store = new JdbcSessionLogStore(jdbc, new SessionEventCodec(new ObjectMapper()),
        new TransactionTemplate(new DataSourceTransactionManager(dataSource)));
  }

  @AfterEach
  void close() {
    if (dataSource != null) dataSource.destroy();
  }

  @Test
  void lateAppendCannotReviveDeletedSession() {
    assertThatThrownBy(() -> store.append("deleted", SessionMetadata.of("labeler-assistant"), 0, List.of(event())))
        .isInstanceOf(SessionRevisionConflictException.class);
    assertThat(jdbc.queryForObject("SELECT status FROM agent_sessions WHERE session_key='deleted'", String.class)).isEqualTo("deleted");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_session_events", Integer.class)).isZero();
  }

  @Test
  void lateCheckpointCannotReviveDeletedSessionAndLoadDoesNotExposeIt() {
    jdbc.update("""
        INSERT INTO agent_session_events(session_id,seq,event_type,payload_json,payload_chars)
        SELECT id,0,'user/message',?,? FROM agent_sessions WHERE session_key='deleted'
        """, new SessionEventCodec(new ObjectMapper()).encode(event().data()), 100);
    jdbc.update("UPDATE agent_sessions SET revision=1 WHERE session_key='deleted'");
    store.saveState("deleted", SessionMetadata.of("labeler-assistant"), SessionState.empty());
    assertThat(jdbc.queryForObject("SELECT status FROM agent_sessions WHERE session_key='deleted'", String.class)).isEqualTo("deleted");
    assertThat(store.load("deleted").events()).isEmpty();
  }

  @Test
  void normalSessionStillAppendsAndRestores() {
    store.append("normal", SessionMetadata.of("labeler-assistant"), 0, List.of(event()));
    var restored = store.load("normal");
    assertThat(restored.events()).hasSize(1);
    assertThat(restored.state().committedEvents()).isEqualTo(1);
  }

  private SessionEvent event() {
    return new SessionEvent(0, Instant.now(), new SessionEventData.UserMessage(
        new Message.User("user", List.of(new TextBlock("hello")), new MessageSource.User())));
  }
}
