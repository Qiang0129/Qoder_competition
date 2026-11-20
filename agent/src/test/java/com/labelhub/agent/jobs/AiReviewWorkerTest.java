package com.labelhub.agent.jobs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.client.BackendClient;
import com.labelhub.agent.config.AgentProperties;
import com.labelhub.agent.model.AiReviewCompleteRequest;
import com.labelhub.agent.model.AiReviewJobClaimResponse;
import com.labelhub.agent.model.AiReviewJobResponse;
import com.labelhub.agent.model.AiReviewLlmResult;
import com.labelhub.agent.review.AiReviewOrchestrator;
import com.labelhub.agent.runtime.AgentRuntimeException;
import com.labelhub.agent.runtime.AgentUsage;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.client.HttpClientErrorException;

/**
 * 心跳与写回契约测试。
 *
 * <p>走真实线程池：心跳必须在模型调用阻塞期间独立续租，用 mock 调度器测不出这一点。
 * 模型调用由 latch 卡住，测试掌握放行时机，避免依赖 sleep 猜时间。
 */
class AiReviewWorkerTest {

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String JOB_ID = "job-1";
  private static final String RUN_TOKEN = "run-token";

  private BackendClient backendClient;
  private AiReviewOrchestrator orchestrator;
  private AgentProperties properties;
  private AiReviewWorker worker;
  private AtomicInteger heartbeats;
  private CountDownLatch reviewStarted;
  private CountDownLatch releaseReview;

  @BeforeEach
  void setUp() throws Exception {
    backendClient = mock(BackendClient.class);
    orchestrator = mock(AiReviewOrchestrator.class);
    properties = new AgentProperties();
    properties.getWorker().setEnabled(true);
    properties.getWorker().setConcurrency(1);
    properties.getWorker().setPollIntervalMs(20);
    properties.getWorker().setIdleDelayMs(20);
    properties.getWorker().setHeartbeatIntervalMs(30);
    worker = new AiReviewWorker(backendClient, orchestrator, properties);
    heartbeats = new AtomicInteger();
    reviewStarted = new CountDownLatch(1);
    releaseReview = new CountDownLatch(1);
    // 只投放一个任务，之后队列空转，避免重复处理干扰断言。
    when(backendClient.claimNext()).thenReturn(claimed()).thenReturn(null);
    doAnswer(invocation -> {
      heartbeats.incrementAndGet();
      return null;
    }).when(backendClient).heartbeat(JOB_ID, RUN_TOKEN);
  }

  @AfterEach
  void tearDown() throws Exception {
    releaseReview.countDown();
    worker.destroy();
  }

  @Test
  void heartbeatsWhileModelCallIsBlockedAndStopsAfterComplete() throws Exception {
    blockReviewReturning(result(new AgentUsage(120, 45, 165)));
    worker.run(null);

    assertThat(reviewStarted.await(3, TimeUnit.SECONDS)).isTrue();
    await().atMost(Duration.ofSeconds(3)).until(() -> heartbeats.get() >= 2);
    releaseReview.countDown();

    ArgumentCaptor<AiReviewCompleteRequest> captor = ArgumentCaptor.forClass(AiReviewCompleteRequest.class);
    verify(backendClient, timeout(3000)).complete(eq(JOB_ID), captor.capture());
    assertThat(captor.getValue().inputTokens()).isEqualTo(120);
    assertThat(captor.getValue().outputTokens()).isEqualTo(45);
    assertThat(captor.getValue().totalTokens()).isEqualTo(165);
    assertThat(captor.getValue().runToken()).isEqualTo(RUN_TOKEN);
    // 快照由 mock 的 Orchestrator 构造（v1 形态），Worker 只透传不改写。
    // 真实 Orchestrator 现在生成 v2；v1/v2 的兼容读取由后端负责，这里不重复断言版本细节。
    assertThat(captor.getValue().executionSnapshot().path("schemaVersion").asInt()).isEqualTo(1);
    assertHeartbeatStopped();
  }

  @Test
  void stopsHeartbeatWhenRunTokenIsStale() throws Exception {
    doAnswer(invocation -> {
      heartbeats.incrementAndGet();
      throw staleRun();
    }).when(backendClient).heartbeat(JOB_ID, RUN_TOKEN);
    blockReviewReturning(result(AgentUsage.empty()));
    worker.run(null);

    assertThat(reviewStarted.await(3, TimeUnit.SECONDS)).isTrue();
    await().atMost(Duration.ofSeconds(3)).until(() -> heartbeats.get() >= 1);
    // 任务已被回收，续租无意义；模型调用仍在进行，不该被心跳失败打断。
    assertHeartbeatStopped();
    assertThat(releaseReview.getCount()).isEqualTo(1);
    releaseReview.countDown();
    verify(backendClient, timeout(3000)).complete(eq(JOB_ID), any());
  }

  @Test
  void keepsHeartbeatOnTransientNetworkError() throws Exception {
    doThrow(new IllegalStateException("connection reset"))
        .doAnswer(invocation -> {
          heartbeats.incrementAndGet();
          return null;
        })
        .when(backendClient).heartbeat(JOB_ID, RUN_TOKEN);
    blockReviewReturning(result(AgentUsage.empty()));
    worker.run(null);

    assertThat(reviewStarted.await(3, TimeUnit.SECONDS)).isTrue();
    // 首次抖动后仍继续续租，说明网络错误没有杀掉心跳。
    await().atMost(Duration.ofSeconds(3)).until(() -> heartbeats.get() >= 2);
    releaseReview.countDown();
    verify(backendClient, timeout(3000)).complete(eq(JOB_ID), any());
  }

  @Test
  void reportsNonRetryableAgentFailure() throws Exception {
    when(orchestrator.review(any())).thenThrow(
        new AgentRuntimeException(AgentRuntimeException.INPUT_TOO_LARGE, "Prompt field 'answer' is too long"));
    worker.run(null);

    verify(backendClient, timeout(3000)).fail(
        eq(JOB_ID), eq(RUN_TOKEN), startsWith("AGENT_INPUT_TOO_LARGE:"), eq(false));
    assertHeartbeatStopped();
  }

  @Test
  void reportsRetryableAgentFailure() throws Exception {
    when(orchestrator.review(any())).thenThrow(
        new AgentRuntimeException(AgentRuntimeException.TIMEOUT, "Model API call timed out"));
    worker.run(null);

    verify(backendClient, timeout(3000)).fail(
        eq(JOB_ID), eq(RUN_TOKEN), startsWith("AGENT_TIMEOUT:"), eq(true));
  }

  @Test
  void leavesRetryableUnsetForUnclassifiedFailure() throws Exception {
    when(orchestrator.review(any())).thenThrow(new IllegalStateException("boom"));
    worker.run(null);

    verify(backendClient, timeout(3000)).fail(
        eq(JOB_ID), eq(RUN_TOKEN), startsWith("LLM_CALL_FAILED:"), isNull());
  }

  /** cancel(false) 不中断已在途的那一次心跳，故允许至多一次尾随；调度器泄漏时 250ms 内会远超一次。 */
  private void assertHeartbeatStopped() {
    int beats = heartbeats.get();
    await().during(Duration.ofMillis(250)).atMost(Duration.ofSeconds(3))
        .until(() -> heartbeats.get() <= beats + 1);
  }

  private void blockReviewReturning(AiReviewLlmResult result) throws Exception {
    when(orchestrator.review(any())).thenAnswer(invocation -> {
      reviewStarted.countDown();
      if (!releaseReview.await(5, TimeUnit.SECONDS)) {
        throw new IllegalStateException("review was never released by the test");
      }
      return result;
    });
  }

  private static AiReviewLlmResult result(AgentUsage usage) throws Exception {
    return new AiReviewLlmResult(
        MAPPER.readTree("{\"accuracy\":88}"),
        88.0,
        "PASS",
        "ok",
        MAPPER.readTree("[]"),
        MAPPER.readTree("[]"),
        MAPPER.readTree("[]"),
        MAPPER.readTree("{}"),
        "gpt-test",
        42,
        usage,
        MAPPER.createObjectNode().put("schemaVersion", 1));
  }

  private static AiReviewJobClaimResponse claimed() throws Exception {
    return new AiReviewJobClaimResponse(
        new AiReviewJobResponse(
            JOB_ID, "annotation-1", "task-1", "标注质量校验", null, null, "running",
            null, null, 0, null, null, null, null, null),
        "task-1",
        "标注质量校验",
        "annotation-1",
        RUN_TOKEN,
        MAPPER.readTree("{\"stem\":\"题干\"}"),
        MAPPER.readTree("{\"answer\":\"A\"}"),
        MAPPER.readTree("{\"fields\":[]}"),
        MAPPER.readTree("{\"dimensions\":[],\"passThreshold\":80,\"needHumanThreshold\":60}"));
  }

  private static HttpClientErrorException staleRun() {
    return HttpClientErrorException.create(
        HttpStatus.CONFLICT,
        "Conflict",
        HttpHeaders.EMPTY,
        "{\"code\":\"AI_REVIEW_RUN_STALE\"}".getBytes(StandardCharsets.UTF_8),
        StandardCharsets.UTF_8);
  }
}
