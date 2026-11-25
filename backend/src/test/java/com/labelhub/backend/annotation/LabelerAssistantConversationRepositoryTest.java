package com.labelhub.backend.annotation;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.DriverManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/** 所有写入只发生在专用连接的临时表内，连接关闭后自动释放。 */
@EnabledIfEnvironmentVariable(named = "LABELHUB_CONVERSATION_TEST_JDBC_URL", matches = ".+")
class LabelerAssistantConversationRepositoryTest {
  private SingleConnectionDataSource dataSource;
  private JdbcTemplate jdbc;
  private LabelerAssistantConversationRepository repository;

  @BeforeEach
  void setUp() throws Exception {
    dataSource = new SingleConnectionDataSource(DriverManager.getConnection(
        System.getenv("LABELHUB_CONVERSATION_TEST_JDBC_URL"), "root",
        System.getenv().getOrDefault("LABELHUB_CONVERSATION_TEST_DB_PASSWORD", "")), true);
    jdbc = new JdbcTemplate(dataSource);
    repository = new LabelerAssistantConversationRepository(jdbc, new ObjectMapper());
    jdbc.execute("""
        CREATE TEMPORARY TABLE agent_sessions (
          id BIGINT PRIMARY KEY AUTO_INCREMENT, session_key VARCHAR(128) UNIQUE,
          agent_code VARCHAR(64), labeler_id BIGINT, title VARCHAR(255), status VARCHAR(32),
          last_message_preview TEXT, visible_from_seq INT DEFAULT 0, revision INT DEFAULT 0,
          turn_count INT DEFAULT 0, last_event_at DATETIME NULL,
          created_at DATETIME DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME DEFAULT CURRENT_TIMESTAMP)
        """);
    jdbc.execute("""
        CREATE TEMPORARY TABLE agent_session_events (
          session_id BIGINT, seq INT, event_type VARCHAR(64), payload_json JSON,
          created_at DATETIME DEFAULT CURRENT_TIMESTAMP)
        """);
    for (String key : new String[] {"owned", "other", "child", "running", "empty"}) {
      jdbc.update("""
          INSERT INTO agent_sessions (session_key,agent_code,labeler_id,status,revision,turn_count)
          VALUES (?,?,?,?,?,1)
          """, key, key.equals("child") ? "labeler-assistant-subagent" : "labeler-assistant",
          key.equals("other") ? 8 : 7, key.equals("running") || key.equals("empty") ? "active" : "completed",
          key.equals("empty") ? 0 : 1);
    }
    jdbc.update("""
        INSERT INTO agent_session_events(session_id,seq,event_type,payload_json)
        SELECT id,0,'user/message',JSON_OBJECT('message',JSON_OBJECT('content',
          JSON_ARRAY(JSON_OBJECT('type','text','text','needle')))) FROM agent_sessions WHERE session_key='owned'
        """);
    jdbc.update("UPDATE agent_sessions SET last_event_at='2099-01-01 00:00:00' WHERE session_key='owned'");
  }

  @AfterEach
  void close() {
    if (dataSource != null) dataSource.destroy();
  }

  @Test
  void deletedConversationDisappearsFromAllReadAndSearchEntriesButEventsRemain() {
    assertThat(repository.findLatest(7).orElseThrow().sessionKey()).isEqualTo("owned");
    assertThat(repository.searchHistory(7, "", "%needle%", 10)).hasSize(1);
    assertThat(repository.findHistoryEvent(7, "owned", 0)).isPresent();
    assertThat(repository.markDeleted("owned", 7)).isEqualTo(1);

    assertThat(repository.findByKey("owned", 7)).isEmpty();
    assertThat(repository.findLatest(7).orElseThrow().sessionKey()).isNotEqualTo("owned");
    assertThat(repository.findRecent(7)).extracting(row -> row.sessionKey()).doesNotContain("owned");
    assertThat(repository.searchHistory(7, "", "%needle%", 10)).isEmpty();
    assertThat(repository.findHistoryEvent(7, "owned", 0)).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_session_events", Integer.class)).isEqualTo(1);
  }

  @Test
  void ownershipAndAgentCodeAreEnforcedByUpdateItself() {
    assertThat(repository.markDeleted("other", 7)).isZero();
    assertThat(repository.markDeleted("child", 7)).isZero();
    assertThat(repository.findByKey("other", 8)).isPresent();
  }

  @Test
  void runningConversationIsProtectedButEmptyAndCompletedSessionsCanBeDeleted() {
    assertThat(repository.markDeleted("running", 7)).isZero();
    assertThat(repository.findByKey("running", 7)).isPresent();
    assertThat(repository.markDeleted("empty", 7)).isEqualTo(1);
    assertThat(repository.markDeleted("owned", 7)).isEqualTo(1);
    assertThat(repository.markDeleted("owned", 7)).isZero();
  }
}
