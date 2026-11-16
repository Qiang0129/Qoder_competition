package com.labelhub.agent.zfr.assistant.history;

import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.infrastructure.backend.BackendModelConfigClient;
import java.time.Duration;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

/**
 * 检索标注助手的历史会话。
 *
 * 原文仍以 agent_zfr 自己的事件日志为唯一记录，本客户端只调用 backend 的只读查询：
 * backend 以登录身份校验「只能查本人会话」，agent 这边拿不到跨标注员的数据。
 */
@Component
public class AssistantHistoryClient {

  private static final Logger log = LoggerFactory.getLogger(AssistantHistoryClient.class);

  private static final String SEARCH_PATH = "/api/agent-internal/assistant/history/search";
  private static final String READ_PATH = "/api/agent-internal/assistant/history/read";

  private final BackendModelConfigClient authClient;
  private final RestClient restClient;

  public AssistantHistoryClient(
      AgentZfrProperties properties,
      BackendModelConfigClient authClient
  ) {
    this.authClient = authClient;

    SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
    requestFactory.setConnectTimeout(Duration.ofSeconds(3));
    requestFactory.setReadTimeout(Duration.ofSeconds(8));

    this.restClient = RestClient.builder()
        .baseUrl(properties.getBackend().getBaseUrl())
        .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
        .requestFactory(requestFactory)
        .build();
  }

  /** 按关键词检索该标注员的历史会话，排除当前会话；失败时抛异常由工具转成错误结果。 */
  public List<HistoryHit> search(
      long labelerId,
      String excludeSessionKey,
      String query,
      int limit
  ) {
    SearchResponse response = callWithRetry(() -> restClient.post()
        .uri(SEARCH_PATH)
        .header(HttpHeaders.AUTHORIZATION, "Bearer " + authClient.accessToken())
        .body(new SearchRequest(labelerId, excludeSessionKey, query, limit))
        .retrieve()
        .body(SearchResponse.class));

    if (response == null || response.items() == null) {
      throw new IllegalStateException("history search returned an empty response");
    }

    return response.items();
  }

  /** 读取一条历史事件的原始内容；只能读自己的会话。 */
  public HistoryEvent read(long labelerId, String sessionKey, long seq) {
    HistoryEvent event = callWithRetry(() -> restClient.get()
        .uri(uriBuilder -> uriBuilder
            .path(READ_PATH)
            .queryParam("labelerId", labelerId)
            .queryParam("sessionKey", sessionKey)
            .queryParam("seq", seq)
            .build())
        .header(HttpHeaders.AUTHORIZATION, "Bearer " + authClient.accessToken())
        .retrieve()
        .body(HistoryEvent.class));

    if (event == null || event.payload() == null) {
      throw new IllegalStateException("history event not found: " + sessionKey + "#" + seq);
    }

    return event;
  }

  /**
   * 令牌可能在长时间空闲后过期：401 时重新登录并重试一次。
   * 其余错误直接抛出，由工具返回失败结果，不静默返回空列表冒充「没有历史」。
   */
  private <T> T callWithRetry(java.util.function.Supplier<T> call) {
    try {
      return call.get();
    } catch (HttpClientErrorException.Unauthorized unauthorized) {
      authClient.invalidateAccessToken();
      try {
        return call.get();
      } catch (RuntimeException failure) {
        log.warn("assistant history retry failed: {}", failure.getMessage());
        throw new IllegalStateException("历史检索服务暂不可用", failure);
      }
    } catch (HttpClientErrorException.NotFound notFound) {
      throw new IllegalStateException("未找到对应的历史记录", notFound);
    } catch (RuntimeException failure) {
      log.warn("assistant history call failed: {}", failure.getMessage());
      throw new IllegalStateException("历史检索服务暂不可用", failure);
    }
  }

  /** backend 查询请求；excludeSessionKey 为空时不排除任何会话。 */
  public record SearchRequest(
      long labelerId,
      String excludeSessionKey,
      String query,
      int limit
  ) {}

  /** 一条历史命中：每个会话只返回最相关的一段片段。 */
  public record HistoryHit(
      String sessionKey,
      String title,
      long seq,
      String eventType,
      String createdAt,
      String snippet
  ) {}

  /** 一条历史事件的原文。 */
  public record HistoryEvent(
      String sessionKey,
      long seq,
      String eventType,
      String createdAt,
      String payload
  ) {}

  private record SearchResponse(List<HistoryHit> items, boolean hasMore) {}
}
