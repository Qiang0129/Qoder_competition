package com.labelhub.agent.review;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.client.BackendClient;
import com.labelhub.agent.config.AgentProperties;
import com.labelhub.agent.model.AiReviewJobClaimResponse;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.model.AiModelRuntimeConfig;
import com.labelhub.agent.parser.AiReviewOutputParser;
import com.labelhub.agent.prompt.PromptTemplateLoader;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.AgentTurnRequest;
import com.labelhub.agent.runtime.AgentTurnResult;
import com.labelhub.agent.runtime.AgentUsage;
import com.labelhub.agent.runtime.ModelConfig;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

class AiReviewOrchestratorTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  /** 指向不存在的路径，确保使用内置兜底提示词，避免受仓库内模板文件影响。 */
  private static final PromptTemplateLoader LOADER = new PromptTemplateLoader("/tmp/labelhub-prompts-not-exist");

  private BackendClient backendClient;
  private AgentProperties properties;
  private AtomicReference<AgentTurnRequest> captured;
  private AiReviewOrchestrator client;

  @BeforeEach
  void setUp() {
    backendClient = mock(BackendClient.class);
    properties = new AgentProperties();
    properties.getLlm().setApiKey("sk-env");
    properties.getLlm().setBaseUrl("https://env.test/v1");
    properties.getLlm().setModel("gpt-env");
    captured = new AtomicReference<>();
    client = new AiReviewOrchestrator(
        backendClient,
        properties,
        MAPPER,
        new AiReviewOutputParser(MAPPER),
        LOADER,
        request -> {
          captured.set(request);
          return new AgentTurnResult("{}", reviewResponse(), AgentUsage.empty(), 42L, 1);
        });
  }

  @Test
  void usesBackendModelConfigAndBuildsReviewPrompt() throws Exception {
    when(backendClient.getModelRuntimeConfig()).thenReturn(new AiModelRuntimeConfig(
        "https://backend.test/v1/", true, "gpt-backend", "medium", "responses", 4, "sk-backend"));

    AiReviewLlmResult result = client.review(job());

    ModelConfig model = captured.get().model();
    assertThat(model.baseUrl()).isEqualTo("https://backend.test/v1");
    assertThat(model.useFullUrl()).isTrue();
    assertThat(model.apiKey()).isEqualTo("sk-backend");
    assertThat(model.model()).isEqualTo("gpt-backend");
    assertThat(model.reasoningEffort()).isEqualTo("medium");
    assertThat(model.wireApi()).isEqualTo("responses");
    assertThat(model.timeoutMs()).isEqualTo(properties.getLlm().getTimeoutMs());

    assertThat(captured.get().outputSchemaName()).isEqualTo("labelhub_ai_review_result");
    assertThat(captured.get().strictOutputSchema()).isTrue();
    assertThat(captured.get().maxTurns()).isEqualTo(1);
    assertThat(captured.get().userPrompt()).contains("标注质量校验").contains("原始题干");
    assertThat(captured.get().outputSchema().path("properties").path("scores").path("properties").has("accuracy"))
        .isTrue();

    assertThat(result.decision()).isEqualTo("PASS");
    assertThat(result.totalScore()).isEqualTo(88.0);
    assertThat(result.modelName()).isEqualTo("gpt-backend");
    assertThat(result.latencyMs()).isEqualTo(42);
  }

  @Test
  void fallsBackToEnvironmentConfigWhenBackendHasNoActiveConfig() throws Exception {
    when(backendClient.getModelRuntimeConfig()).thenThrow(notFound());

    client.review(job());

    ModelConfig model = captured.get().model();
    assertThat(model.baseUrl()).isEqualTo("https://env.test/v1");
    assertThat(model.apiKey()).isEqualTo("sk-env");
    assertThat(model.model()).isEqualTo("gpt-env");
    assertThat(model.useFullUrl()).isFalse();
  }

  @Test
  void rejectsIncompleteBackendConfig() {
    when(backendClient.getModelRuntimeConfig()).thenReturn(new AiModelRuntimeConfig(
        "https://backend.test/v1", false, "gpt-backend", "high", "responses", 2, ""));

    assertThatThrownBy(() -> client.review(job()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Backend model runtime config is incomplete");
  }

  @Test
  void propagatesAgentRuntimeErrorCodes() {
    when(backendClient.getModelRuntimeConfig()).thenReturn(new AiModelRuntimeConfig(
        "https://backend.test/v1", false, "gpt-backend", "high", "responses", 2, "sk-backend"));
    client = new AiReviewOrchestrator(
        backendClient,
        properties,
        MAPPER,
        new AiReviewOutputParser(MAPPER),
        LOADER,
        request -> {
          throw new AgentRuntimeException(AgentRuntimeException.TIMEOUT, "Model API call timed out");
        });

    assertThatThrownBy(() -> client.review(job()))
        .isInstanceOf(AgentRuntimeException.class)
        .extracting(exception -> ((AgentRuntimeException) exception).errorCode())
        .isEqualTo(AgentRuntimeException.TIMEOUT);
  }

  private static HttpClientErrorException notFound() {
    return HttpClientErrorException.create(
        HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, new byte[0], null);
  }

  private static AiReviewJobClaimResponse job() throws Exception {
    return new AiReviewJobClaimResponse(
        null,
        "task-1",
        "标注质量校验",
        "annotation-1",
        "run-token",
        MAPPER.readTree("{\"stem\":\"原始题干\"}"),
        MAPPER.readTree("{\"answer\":\"A\"}"),
        MAPPER.readTree("{\"fields\":[]}"),
        MAPPER.readTree("""
            {"dimensions":[{"key":"accuracy","maxScore":100,"weight":1}],
             "passThreshold":80,"needHumanThreshold":60}
            """));
  }

  private static JsonNode reviewResponse() {
    try {
      return MAPPER.readTree("""
          {"output_text":"{\\"scores\\":{\\"accuracy\\":88},\\"totalScore\\":88,\\"decision\\":\\"PASS\\",\\"comment\\":\\"ok\\",\\"riskFlags\\":[],\\"evidence\\":[]}"}
          """);
    } catch (Exception exception) {
      throw new IllegalStateException(exception);
    }
  }
}
