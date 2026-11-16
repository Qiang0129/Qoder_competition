package com.labelhub.backend.annotation;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.annotation.AssistantHistorySearchResponse.Hit;
import com.labelhub.backend.annotation.LabelerAssistantConversationRepository.HistoryEventRow;
import com.labelhub.backend.annotation.LabelerAssistantConversationRepository.HistoryHitRow;
import com.labelhub.backend.auth.ApiException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * 标注助手历史检索的查询与片段拼装。
 *
 * 只做只读查询：查询范围由调用方传入的 labelerId 决定（该身份来自 backend
 * 自己的会话数据，不接受模型填写），默认排除当前会话，不给跨标注员的数据。
 */
@Service
public class AssistantHistoryService {

  private static final int MAX_QUERY_LENGTH = 100;
  private static final int MAX_LIMIT = 10;
  private static final int DEFAULT_LIMIT = 5;

  /** 每会话只留一条命中，所以候选数按上限的若干倍取，避免近期会话把结果占满。 */
  private static final int CANDIDATE_FACTOR = 8;

  /** 片段前后各保留的字数。 */
  private static final int SNIPPET_RADIUS = 80;

  private static final int MAX_SESSION_KEY_LENGTH = 128;

  private final LabelerAssistantConversationRepository repository;
  private final ObjectMapper objectMapper;

  public AssistantHistoryService(
      LabelerAssistantConversationRepository repository,
      ObjectMapper objectMapper) {
    this.repository = repository;
    this.objectMapper = objectMapper;
  }

  /** 按关键词检索该标注员的会话，每个会话只返回最相关的一条命中。 */
  public AssistantHistorySearchResponse search(
      long labelerId,
      String excludeSessionKey,
      String query,
      int limit
  ) {
    String keyword = normalizeQuery(query);
    int size = normalizeLimit(limit);
    List<HistoryHitRow> candidates = repository.searchHistory(
        labelerId,
        normalizeExclude(excludeSessionKey),
        likePattern(keyword),
        size * CANDIDATE_FACTOR);

    List<Hit> hits = new ArrayList<>(size);
    Set<String> seen = new LinkedHashSet<>();

    for (HistoryHitRow candidate : candidates) {
      if (hits.size() == size) {
        break;
      }
      if (!seen.add(candidate.sessionKey())) {
        continue;
      }
      hits.add(new Hit(
          candidate.sessionKey(),
          blankToNull(candidate.title()),
          candidate.seq(),
          candidate.eventType(),
          format(candidate.createdAt()),
          snippet(candidate.payload(), keyword)));
    }

    return new AssistantHistorySearchResponse(List.copyOf(hits), candidates.size() > hits.size());
  }

  /** 读取一条历史事件原文；会话必须属于该标注员。 */
  public AssistantHistoryEventResponse read(long labelerId, String sessionKey, long seq) {
    String key = normalizeSessionKey(sessionKey);
    if (seq < 0) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_HISTORY_SEQ", "history seq must not be negative");
    }

    HistoryEventRow row = repository.findHistoryEvent(labelerId, key, seq)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND, "HISTORY_EVENT_NOT_FOUND", "history event not found"));

    return new AssistantHistoryEventResponse(
        row.sessionKey(),
        row.seq(),
        row.eventType(),
        format(row.createdAt()),
        row.payload());
  }

  private String normalizeQuery(String query) {
    String keyword = query == null ? "" : query.trim();
    if (keyword.isEmpty() || keyword.length() > MAX_QUERY_LENGTH) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_HISTORY_QUERY",
          "history query must be 1-" + MAX_QUERY_LENGTH + " characters");
    }
    return keyword;
  }

  private int normalizeLimit(int limit) {
    if (limit <= 0) {
      return DEFAULT_LIMIT;
    }
    return Math.min(limit, MAX_LIMIT);
  }

  private String normalizeExclude(String sessionKey) {
    return sessionKey == null || sessionKey.isBlank() ? null : sessionKey.trim();
  }

  private String normalizeSessionKey(String sessionKey) {
    String key = sessionKey == null ? "" : sessionKey.trim();
    if (key.isEmpty() || key.length() > MAX_SESSION_KEY_LENGTH) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST, "INVALID_CONVERSATION_KEY", "assistant conversation key is invalid");
    }
    return key;
  }

  /**
   * 关键词按字面匹配：转义 LIKE 通配符，避免标注员的 % 或 _ 变成全表扫描。
   */
  private String likePattern(String keyword) {
    String escaped = keyword
        .replace("\\", "\\\\")
        .replace("%", "\\%")
        .replace("_", "\\_");
    return "%" + escaped + "%";
  }

  /**
   * 从事件负载里截出一段命中片段。
   *
   * 事件负载形如 {"message":{"content":[{"type":"text","text":"..."}]}}；
   * 找不到关键词时退化为开头一段，仍然比返回整段 JSON 更有用。
   */
  private String snippet(String payload, String keyword) {
    String text = extractText(payload);
    if (text.isBlank()) {
      return "";
    }

    int index = indexOfIgnoreCase(text, keyword);
    if (index < 0) {
      return collapse(text, 0, Math.min(text.length(), SNIPPET_RADIUS * 2));
    }

    int start = Math.max(0, index - SNIPPET_RADIUS);
    int end = Math.min(text.length(), index + keyword.length() + SNIPPET_RADIUS);
    String fragment = collapse(text, start, end);
    return (start > 0 ? "…" : "") + fragment + (end < text.length() ? "…" : "");
  }

  private String extractText(String payload) {
    if (payload == null || payload.isBlank()) {
      return "";
    }
    try {
      JsonNode content = objectMapper.readTree(payload).path("message").path("content");
      StringBuilder text = new StringBuilder();
      for (JsonNode block : content) {
        if (!"text".equals(block.path("type").asText())) {
          continue;
        }
        String value = block.path("text").asText("");
        if (value.isBlank()) {
          continue;
        }
        if (text.length() > 0) {
          text.append('\n');
        }
        text.append(value);
      }
      return text.toString();
    } catch (JsonProcessingException malformed) {
      return "";
    }
  }

  private static int indexOfIgnoreCase(String text, String keyword) {
    return text.toLowerCase(Locale.ROOT).indexOf(keyword.toLowerCase(Locale.ROOT));
  }

  private static String collapse(String text, int start, int end) {
    return text.substring(start, end).strip().replaceAll("\\s+", " ");
  }

  private static String blankToNull(String value) {
    return value == null || value.isBlank() ? null : value;
  }

  private static String format(LocalDateTime value) {
    return value == null ? null : value.toString();
  }
}
