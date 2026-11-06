package com.labelhub.agent;

import static org.assertj.core.api.Assertions.assertThat;

import com.labelhub.agent.runtime.AgentRuntime;
import com.labelhub.agent.runtime.ModelClient;
import com.labelhub.agent.runtime.ResponsesModelClient;
import com.labelhub.agent.runtime.SimpleAgentRuntime;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 校验 Agent 上下文可以正常装配：runtime 层只有一个 ModelClient 与一个 AgentRuntime 实现，不存在歧义 Bean。
 */
@SpringBootTest(properties = "labelhub.worker.enabled=false")
class AgentContextSmokeTest {

  @Autowired
  private AgentRuntime agentRuntime;

  @Autowired
  private ModelClient modelClient;

  @Test
  void wiresSingleRuntimeImplementation() {
    assertThat(agentRuntime).isInstanceOf(SimpleAgentRuntime.class);
    assertThat(modelClient).isInstanceOf(ResponsesModelClient.class);
  }
}
