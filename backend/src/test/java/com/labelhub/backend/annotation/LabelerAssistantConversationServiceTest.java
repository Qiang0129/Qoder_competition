package com.labelhub.backend.annotation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.labelhub.backend.annotation.LabelerAssistantConversationRepository.SessionRow;
import com.labelhub.backend.annotation.LabelerAssistantConversationRepository.SessionSummaryRow;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;

/**
 * 会话归属语义：一条会话只属于一个标注员，但覆盖该标注员的全部作业。
 *
 * 因此这里重点锁两件事：会话键只由 labelerId 派生，以及别人的 sessionKey 不能打开。
 */
class LabelerAssistantConversationServiceTest {

  private LabelerAssistantConversationRepository repository;
  private LabelerAssistantConversationService service;

  @BeforeEach
  void setUp() {
    repository = mock(LabelerAssistantConversationRepository.class);
    service = new LabelerAssistantConversationService(repository);
  }

  @Test
  void currentShouldCreateConversationKeyedByLabelerOnly() {
    when(repository.findLatest(7L)).thenReturn(Optional.empty());
    when(repository.findByKey(anyString(), eq(7L)))
        .thenAnswer(invocation -> Optional.of(session(invocation.getArgument(0))));

    AssistantConversationResponse response = service.current(auth(7L));

    ArgumentCaptor<String> createdKey = ArgumentCaptor.forClass(String.class);
    verify(repository).create(eq(7L), createdKey.capture(), any());
    assertThat(createdKey.getValue()).startsWith("labeler-assistant:labeler-7:conv-");
    assertThat(response.sessionKey()).isEqualTo(createdKey.getValue());
    assertThat(response.messages()).isEmpty();
  }

  @Test
  void openShouldRejectConversationOfAnotherLabeler() {
    String foreignKey = "labeler-assistant:labeler-9:conv-abc";
    when(repository.findByKey(foreignKey, 7L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.open(auth(7L), foreignKey))
        .isInstanceOf(ApiException.class)
        .hasMessageContaining("not found")
        .extracting(error -> ((ApiException) error).getCode())
        .isEqualTo("CONVERSATION_NOT_FOUND");
  }

  @Test
  void resolveSessionKeyShouldFallBackToCurrentConversationWhenMissing() {
    when(repository.findLatest(7L))
        .thenReturn(Optional.of(session("labeler-assistant:labeler-7:conv-1")));

    assertThat(service.resolveSessionKey(7L, null))
        .isEqualTo("labeler-assistant:labeler-7:conv-1");
    assertThat(service.resolveSessionKey(7L, "   "))
        .isEqualTo("labeler-assistant:labeler-7:conv-1");
  }

  @Test
  void resolveSessionKeyShouldRejectConversationOfAnotherLabeler() {
    String foreignKey = "labeler-assistant:labeler-9:conv-abc";
    when(repository.findByKey(foreignKey, 7L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.resolveSessionKey(7L, foreignKey))
        .isInstanceOf(ApiException.class)
        .extracting(error -> ((ApiException) error).getCode())
        .isEqualTo("CONVERSATION_NOT_FOUND");
  }

  @Test
  void resolveSessionKeyShouldDegradeWithoutHistoryWhenStorageIsUnavailable() {
    String requestedKey = "labeler-assistant:labeler-9:conv-abc";
    when(repository.findByKey(requestedKey, 7L))
        .thenThrow(new DataAccessResourceFailureException("db down"));

    // 降级时丢弃客户端传入的会话键，避免绕过归属校验
    assertThat(service.resolveSessionKey(7L, requestedKey))
        .isEqualTo("labeler-assistant:labeler-7:conv-offline");
  }

  @Test
  void listShouldUseFirstQuestionAsConversationTitle() {
    when(repository.findRecent(7L)).thenReturn(List.of(new SessionSummaryRow(
        "labeler-assistant:labeler-7:conv-1",
        null,
        "completed",
        "助手回复预览",
        2,
        LocalDateTime.of(2026, 11, 10, 10, 0),
        "  这道题要判断什么?\n第二行  ")));

    List<AssistantConversationSummary> conversations = service.list(auth(7L));

    assertThat(conversations).hasSize(1);
    assertThat(conversations.get(0).title()).isEqualTo("这道题要判断什么? 第二行");
    assertThat(conversations.get(0).turnCount()).isEqualTo(2);
    assertThat(conversations.get(0).updatedAt()).isEqualTo("2026-11-10T10:00");
  }

  @Test
  void currentShouldRejectNonLabeler() {
    AuthenticatedUser owner =
        new AuthenticatedUser(7L, "owner-7", "任务主", List.of("owner"), List.of());
    Authentication authentication = new TestingAuthenticationToken(owner, null);

    assertThatThrownBy(() -> service.current(authentication))
        .isInstanceOf(ApiException.class)
        .extracting(error -> ((ApiException) error).getCode())
        .isEqualTo("FORBIDDEN");
  }

  @Test
  void deleteOnlyUpdatesOwnedConversation() {
    String key = "labeler-assistant:labeler-7:conv-owned";
    when(repository.findByKey(key, 7L)).thenReturn(Optional.of(session(key)));
    when(repository.markDeleted(key, 7L)).thenReturn(1);

    service.delete(auth(7L), key);

    verify(repository).markDeleted(key, 7L);
  }

  @Test
  void deleteCannotTargetAnotherLabelersConversation() {
    String key = "labeler-assistant:labeler-8:conv-private";
    when(repository.findByKey(key, 7L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.delete(auth(7L), key))
        .isInstanceOfSatisfying(ApiException.class, error -> {
          assertThat(error.getCode()).isEqualTo("CONVERSATION_NOT_FOUND");
          assertThat(error.getStatus()).isEqualTo(org.springframework.http.HttpStatus.NOT_FOUND);
        });
    verify(repository, never()).markDeleted(anyString(), anyLong());
  }

  @Test
  void deleteRejectsRunningConversationWhenConditionalUpdateFails() {
    String key = "labeler-assistant:labeler-7:conv-running";
    when(repository.findByKey(key, 7L)).thenReturn(Optional.of(session(key)));
    when(repository.markDeleted(key, 7L)).thenReturn(0);

    assertThatThrownBy(() -> service.delete(auth(7L), key))
        .isInstanceOfSatisfying(ApiException.class, error -> {
          assertThat(error.getCode()).isEqualTo("CONVERSATION_BUSY");
          assertThat(error.getStatus()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
        });
  }

  @Test
  void deletedConversationCannotResolveForNewMessages() {
    String key = "labeler-assistant:labeler-7:conv-deleted";
    when(repository.findByKey(key, 7L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.resolveSessionKey(7L, key))
        .isInstanceOfSatisfying(ApiException.class, error ->
            assertThat(error.getCode()).isEqualTo("CONVERSATION_NOT_FOUND"));
  }

  @Test
  void invalidDeleteKeyDoesNotReachStorage() {
    assertThatThrownBy(() -> service.delete(auth(7L), "  "))
        .isInstanceOfSatisfying(ApiException.class, error ->
            assertThat(error.getCode()).isEqualTo("INVALID_CONVERSATION_KEY"));
    verify(repository, never()).markDeleted(anyString(), anyLong());
  }

  private Authentication auth(long labelerId) {
    AuthenticatedUser principal = new AuthenticatedUser(
        labelerId, "labeler-" + labelerId, "标注员", List.of("labeler"), List.of());
    return new TestingAuthenticationToken(principal, null);
  }

  private SessionRow session(String sessionKey) {
    LocalDateTime now = LocalDateTime.of(2026, 11, 10, 9, 0);
    return new SessionRow(1L, sessionKey, null, "active", null, 0, now, now, now);
  }
}
