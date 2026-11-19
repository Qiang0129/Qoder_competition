package com.labelhub.agent.zfr.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.infrastructure.tool.FileToolOutputStore;
import com.labelhub.agent.zfr.runtime.tool.output.IToolOutputStore;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 长工具结果的全文存储装配。
 *
 * 关闭时不注册 Bean：运行层不缩略、模型侧也不注册 read_tool_result，
 * 两条路径同时消失，不会出现「有恢复地址但读不到」的半开状态。
 * 存储根目录与会话日志同机，容器部署需要把它挂成持久卷。
 */
@Configuration(proxyBeanMethods = false)
public class ToolOutputConfiguration {

  @Bean
  @ConditionalOnProperty(
      prefix = "labelhub.zfr.tool-output",
      name = "enabled",
      havingValue = "true",
      matchIfMissing = true)
  public IToolOutputStore fileToolOutputStore(
      AgentZfrProperties properties,
      ObjectMapper objectMapper
  ) {
    return new FileToolOutputStore(properties, objectMapper);
  }
}
