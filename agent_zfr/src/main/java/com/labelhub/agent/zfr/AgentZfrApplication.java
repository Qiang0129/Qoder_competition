package com.labelhub.agent.zfr;

import com.labelhub.agent.zfr.config.AgentZfrProperties;
import org.slf4j.bridge.SLF4JBridgeHandler;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * AI 标注助手（ReAct 版）独立服务。
 *
 * 旧实现仍保留在 backend 的 LabelerAssistantService 中，此处只承载新的 ReAct 流程，
 * 通过 backend 的开关决定标注助手实际走向新旧哪一条链路。
 */
@SpringBootApplication
@EnableConfigurationProperties(AgentZfrProperties.class)
public class AgentZfrApplication {

  public static void main(String[] args) {
    // runtime 层统一用 System.Logger（JUL）记录模型调用诊断，
    // Spring Boot 默认不桥接 JUL，不安装桥接时这些 WARNING/ERROR 会完全丢失。
    SLF4JBridgeHandler.removeHandlersForRootLogger();
    SLF4JBridgeHandler.install();

    SpringApplication.run(AgentZfrApplication.class, args);
  }
}
