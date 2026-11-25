package com.labelhub.agent.zfr.assistant.subagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.assistant.model.ModelRuntimeConfig;
import com.labelhub.agent.zfr.assistant.permission.AssistantPermissionPolicy;
import com.labelhub.agent.zfr.assistant.permission.AssistantToolScope;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.assistant.validation.AssistantAnswerValidator;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.config.RuntimeServicePlugins;
import com.labelhub.agent.zfr.infrastructure.backend.BackendModelConfigClient;
import com.labelhub.agent.zfr.infrastructure.llm.ChatCompletionsLlmRuntime;
import com.labelhub.agent.zfr.infrastructure.llm.ChatCompletionsRuntimeFactory;
import com.labelhub.agent.zfr.runtime.CancellationSource;
import com.labelhub.agent.zfr.runtime.llm.FinishReason;
import com.labelhub.agent.zfr.runtime.llm.StreamChunk;
import com.labelhub.agent.zfr.runtime.llm.ToolCallBlock;
import com.labelhub.agent.zfr.runtime.telemetry.IRuntimeTelemetry;
import java.util.List;
import java.util.concurrent.Flow;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class SubagentStepBudgetTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final AgentZfrProperties properties = new AgentZfrProperties();
  private final AtomicInteger modelCalls = new AtomicInteger();
  private ChatCompletionsLlmRuntime llm;
  private AssistantSubagentService service;

  @BeforeEach
  void setUp() {
    var factory = mock(ChatCompletionsRuntimeFactory.class);
    llm = mock(ChatCompletionsLlmRuntime.class);
    when(factory.create(any(), anyString(), anyBoolean(), anyBoolean())).thenReturn(llm);
    var plugins = mock(RuntimeServicePlugins.class);
    when(plugins.models()).thenReturn(factory);
    when(plugins.telemetry()).thenReturn(IRuntimeTelemetry.NOOP);
    var models = mock(BackendModelConfigClient.class);
    when(models.resolve()).thenReturn(new ModelRuntimeConfig("https://example.invalid/v1", false,
        "test", "test-model", null, "chat_completions"));
    var skills = mock(AssistantSkillCatalog.class);
    when(skills.renderIndex("7")).thenReturn("");
    when(skills.list("7")).thenReturn(List.of());
    service = new AssistantSubagentService(mapper, properties, plugins, models,
        new AssistantAnswerValidator(mapper), skills, null);
  }

  @AfterEach
  void tearDown() {
    service.shutdown();
  }

  static Stream<SubagentProfile> profiles() {
    return SubagentProfile.defaults().stream();
  }

  @ParameterizedTest
  @MethodSource("profiles")
  void everyRoleCanReadFourFactsAndSubmitFindings(SubagentProfile profile) {
    scriptedReadsThenFindings(4);

    var result = run(profile);

    assertThat(result.status()).isEqualTo("pass");
    assertThat(result.steps()).isEqualTo(5);
    assertThat(result.toolCalls()).isEqualTo(4);
    assertThat(modelCalls).hasValue(5);
  }

  @Test
  void explicitHigherBudgetIsNotSilentlyLimitedByEvidenceRole() {
    properties.getZfr().getSubagents().setMaxStepsPerRun(10);
    properties.getZfr().getSubagents().setMaxToolCallsPerRun(12);
    scriptedReadsThenFindings(8);

    var result = run(SubagentProfile.EVIDENCE);

    assertThat(result.status()).isEqualTo("pass");
    assertThat(result.steps()).isEqualTo(9);
    assertThat(modelCalls).hasValue(9);
  }

  @Test
  void explicitLowerBudgetStillStopsFurtherModelRequests() {
    properties.getZfr().getSubagents().setMaxStepsPerRun(2);
    scriptedReadsThenFindings(4);

    var result = run(SubagentProfile.EVIDENCE);

    assertThat(result.hasVerdict()).isFalse();
    assertThat(result.errorCode()).isEqualTo("MAX_STEPS_REACHED");
    assertThat(modelCalls).hasValue(2);
  }

  private SubagentResult run(SubagentProfile profile) {
    var snapshot = new AssignmentSnapshot("1", "2", "test task", "3", "text", "claimed", true,
        mapper.createObjectNode().put("text", "source evidence"), mapper.createArrayNode(),
        mapper.createObjectNode(), mapper.createObjectNode(), "review", mapper.createObjectNode());
    var scope = AssistantToolScope.main("chat", AssistantPermissionPolicy.of(List.of("read", "review")));
    var source = new CancellationSource();
    var budget = new SubagentBudget(properties.getZfr().getSubagents());
    try (var permit = budget.acquire(source.token())) {
      assertThat(permit).isNotNull();
      return service.runManaged(profile, snapshot, "7", scope, permit, source.token(), "check", null);
    }
  }

  /** 仅模型响应使用脚本；工具、作用域和 ReAct 循环均使用真实实现。 */
  private void scriptedReadsThenFindings(int reads) {
    List<String> tools = List.of("get_assignment_brief", "get_item_content", "get_form_schema", "get_current_draft");
    when(llm.stream(any(), any())).thenAnswer(invocation -> (Flow.Publisher<StreamChunk>) subscriber ->
        subscriber.onSubscribe(new Flow.Subscription() {
          boolean sent;
          public void request(long n) {
            if (sent) return;
            sent = true;
            int index = modelCalls.getAndIncrement();
            String name = index < reads ? tools.get(index % tools.size()) : "submit_findings";
            String arguments = index < reads ? "{}" :
                "{\"status\":\"pass\",\"summary\":\"checked\",\"findings\":[],\"suggestions\":[]}";
            subscriber.onNext(new StreamChunk.BlockEnd(0, new ToolCallBlock("call-" + index, name, arguments)));
            subscriber.onNext(new StreamChunk.Finish(new FinishReason.ToolCalls()));
            subscriber.onComplete();
          }
          public void cancel() { sent = true; }
        }));
  }
}
