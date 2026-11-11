package com.labelhub.agent.zfr.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.infrastructure.session.JdbcSessionLogStore;
import com.labelhub.agent.zfr.infrastructure.session.SessionEventCodec;
import com.labelhub.agent.zfr.runtime.session.ISessionLogStore;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 会话持久化的装配。
 *
 * 这里自建数据源而不是复用 Spring Boot 自动配置：agent_zfr 不是业务服务，
 * 关闭该开关时不应因为缺少数据库连接而无法启动。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(
    prefix = "labelhub.zfr.session",
    name = "enabled",
    havingValue = "true",
    matchIfMissing = true)
public class SessionStoreConfiguration {

  @Bean(destroyMethod = "close")
  public DataSource sessionDataSource(AgentZfrProperties properties) {
    AgentZfrProperties.Session session = properties.getZfr().getSession();

    HikariConfig config = new HikariConfig();
    config.setPoolName("labelhub-zfr-session");
    config.setJdbcUrl(session.getUrl());
    config.setUsername(session.getUsername());
    config.setPassword(session.getPassword());
    config.setMaximumPoolSize(Math.max(1, session.getMaxPoolSize()));
    config.setConnectionTimeout(Math.max(500, session.getConnectionTimeoutMs()));
    // 数据库暂时不可达时允许启动，首次写入失败后本轮退化为内存会话。
    config.setInitializationFailTimeout(-1);

    return new HikariDataSource(config);
  }

  @Bean
  public ISessionLogStore sessionLogStore(
      DataSource sessionDataSource,
      ObjectMapper objectMapper
  ) {
    DataSourceTransactionManager transactionManager =
        new DataSourceTransactionManager(sessionDataSource);

    return new JdbcSessionLogStore(
        new JdbcTemplate(sessionDataSource),
        new SessionEventCodec(objectMapper),
        new TransactionTemplate(transactionManager)
    );
  }

  /** 启动时探一次库，把账号/库名/迁移问题直接写到启动日志。 */
  @Bean
  public SessionStoreHealthCheck sessionStoreHealthCheck(
      DataSource sessionDataSource,
      AgentZfrProperties properties
  ) {
    return new SessionStoreHealthCheck(sessionDataSource, properties.getZfr().getSession());
  }
}
