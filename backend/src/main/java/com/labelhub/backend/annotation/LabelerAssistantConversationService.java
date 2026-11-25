package com.labelhub.backend.annotation;

import com.labelhub.backend.annotation.LabelerAssistantConversationRepository.ConversationMessage;
import com.labelhub.backend.annotation.LabelerAssistantConversationRepository.SessionRow;
import com.labelhub.backend.annotation.LabelerAssistantConversationRepository.SessionSummaryRow;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

/**
 * 标注助手会话的归属与视图组装。
 *
 * 一条会话只属于一个标注员，但覆盖该标注员的全部作业：切换作业时前端
 * 继续使用同一个 sessionKey，历史消息自然衔接；标注员之间则通过
 * labeler_id 条件彻底隔离，客户端无法通过传入别人的 sessionKey 读取会话。
 */
@Service
public class LabelerAssistantConversationService {

  private static final System.Logger LOG =
      System.getLogger(LabelerAssistantConversationService.class.getName());

  /** 会话键前缀固定，便于在 agent_sessions 中定位标注助手产生的会话。 */
  private static final String KEY_PREFIX = "labeler-assistant:labeler-";

  private static final String KEY_SUFFIX = ":conv-";

  /** 与 agent_sessions.session_key 的列宽保持一致。 */
  private static final int MAX_SESSION_KEY_LENGTH = 128;

  /** 列表标题取首个提问的最多字数。 */
  private static final int TITLE_LENGTH = 40;

  private final LabelerAssistantConversationRepository repository;

  public LabelerAssistantConversationService(LabelerAssistantConversationRepository repository) {
    this.repository = repository;
  }

  /** 当前会话：没有历史会话时新建一条空会话，保证前端总能拿到 sessionKey。 */
  public AssistantConversationResponse current(Authentication authentication) {
    return toResponse(currentOrCreate(requireLabeler(authentication).id()));
  }

  /** 新建会话：旧会话保留，只是前端换用新的 sessionKey。 */
  public AssistantConversationResponse create(Authentication authentication) {
    return toResponse(createConversation(requireLabeler(authentication).id()));
  }

  /** 按会话键打开历史会话，只能打开自己的会话。 */
  public AssistantConversationResponse open(Authentication authentication, String sessionKey) {
    AuthenticatedUser labeler = requireLabeler(authentication);
    return toResponse(requireConversation(normalizeSessionKey(sessionKey), labeler.id()));
  }

  /** 删除只影响当前标注员的历史入口，不删除其标注答案或个人规范。 */
  public void delete(Authentication authentication, String sessionKey) {
    long labelerId = requireLabeler(authentication).id();
    String key = requireConversation(normalizeSessionKey(sessionKey), labelerId).sessionKey();
    if (repository.markDeleted(key, labelerId) == 0) {
      // 条件更新失败时重新校验归属，避免把已不存在的会话误报为正在运行。
      requireConversation(key, labelerId);
      throw new ApiException(HttpStatus.CONFLICT, "CONVERSATION_BUSY",
          "对话正在生成，请等待本轮结束后再删除。");
    }
  }

  /** 该标注员最近的会话，用于前端在多个对话之间切换。 */
  public List<AssistantConversationSummary> list(Authentication authentication) {
    AuthenticatedUser labeler = requireLabeler(authentication);
    return repository.findRecent(labeler.id()).stream()
        .map(row -> new AssistantConversationSummary(
            row.sessionKey(),
            conversationTitle(row),
            row.lastMessagePreview(),
            row.status(),
            row.turnCount(),
            format(row.activityAt())))
        .toList();
  }

  /**
   * 会话没有显式标题时用首个提问截断代替。
   * 列表标题是给人看的第一眼入口，比助手回复的预览更容易辨认。
   */
  private String conversationTitle(SessionSummaryRow row) {
    if (row.title() != null && !row.title().isBlank()) {
      return row.title();
    }
    String firstUserText = row.firstUserText();
    if (firstUserText == null || firstUserText.isBlank()) {
      return null;
    }
    String text = firstUserText.strip().replaceAll("\\s+", " ");
    return text.length() <= TITLE_LENGTH ? text : text.substring(0, TITLE_LENGTH) + "…";
  }

  /**
   * 对话请求实际使用的会话键。
   *
   * 未指定时沿用当前会话；指定时必须存在且属于当前标注员，否则直接报错，
   * 避免把两个标注员的消息写进同一条会话。
   *
   * 会话表不可用时退化为无历史会话：标注助手要先能回答，记忆是增强能力。
   * 降级时丢弃客户端传入的键，避免绕过归属校验。
   */
  public String resolveSessionKey(long labelerId, String requestedSessionKey) {
    try {
      return resolveConversationKey(labelerId, requestedSessionKey);
    } catch (DataAccessException unavailable) {
      LOG.log(System.Logger.Level.WARNING,
          "assistant conversation storage unavailable; answering without history: "
              + unavailable.getMessage());
      return KEY_PREFIX + labelerId + KEY_SUFFIX + "offline";
    }
  }

  private String resolveConversationKey(long labelerId, String requestedSessionKey) {
    if (requestedSessionKey == null || requestedSessionKey.isBlank()) {
      return currentOrCreate(labelerId).sessionKey();
    }
    return requireConversation(normalizeSessionKey(requestedSessionKey), labelerId).sessionKey();
  }

  private SessionRow currentOrCreate(long labelerId) {
    return repository.findLatest(labelerId).orElseGet(() -> createConversation(labelerId));
  }

  private SessionRow createConversation(long labelerId) {
    String sessionKey = KEY_PREFIX + labelerId + KEY_SUFFIX + UUID.randomUUID();
    repository.create(labelerId, sessionKey, null);
    return requireConversation(sessionKey, labelerId);
  }

  private SessionRow requireConversation(String sessionKey, long labelerId) {
    return repository.findByKey(sessionKey, labelerId)
        .orElseThrow(() -> new ApiException(
            HttpStatus.NOT_FOUND,
            "CONVERSATION_NOT_FOUND",
            "assistant conversation not found"));
  }

  private String normalizeSessionKey(String sessionKey) {
    String key = sessionKey == null ? "" : sessionKey.trim();
    if (key.isBlank() || key.length() > MAX_SESSION_KEY_LENGTH) {
      throw new ApiException(
          HttpStatus.BAD_REQUEST,
          "INVALID_CONVERSATION_KEY",
          "assistant conversation key is invalid");
    }
    return key;
  }

  /**
   * 校验会话属于当前标注员，并返回规范化后的会话键。
   *
   * 主动提问的回答只能落在自己的会话里；否则任意标注员都能用别人的
   * sessionKey 抢答，从而影响他人的对话。
   */
  public String requireOwnedSession(Authentication authentication, String sessionKey) {
    AuthenticatedUser labeler = requireLabeler(authentication);
    return requireConversation(normalizeSessionKey(sessionKey), labeler.id()).sessionKey();
  }

  private AssistantConversationResponse toResponse(SessionRow row) {
    List<ConversationMessage> messages = repository.findMessages(row.id(), row.visibleFromSeq());
    List<AssistantConversationResponse.Message> visible = messages.stream()
        // 工具事件的 content 可能为空（无参工具），但它本身仍是一条有效卡片。
        .filter(message -> "tool".equals(message.role()) || !message.content().isBlank())
        .map(message -> new AssistantConversationResponse.Message(
            message.role(),
            message.content(),
            format(message.createdAt()),
            message.callId(),
            message.name(),
            message.error()))
        .toList();

    return new AssistantConversationResponse(
        row.sessionKey(),
        row.title(),
        row.status(),
        row.lastMessagePreview(),
        format(row.updatedAt()),
        visible);
  }

  /** 前端按本地时间格式化，这里保持不带时区的 ISO-8601。 */
  private String format(LocalDateTime value) {
    return value == null ? null : value.toString();
  }

  private AuthenticatedUser requireLabeler(Authentication authentication) {
    if (authentication == null
        || !(authentication.getPrincipal() instanceof AuthenticatedUser principal)) {
      throw new ApiException(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "missing or invalid token");
    }
    if (!principal.roles().contains("labeler")) {
      throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "labeler role is required");
    }
    return principal;
  }
}
