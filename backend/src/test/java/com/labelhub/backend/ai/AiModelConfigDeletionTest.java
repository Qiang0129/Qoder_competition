package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
class AiModelConfigDeletionTest {

  @Mock
  private AiModelConfigRepository configRepository;

  @Mock
  private AiReviewModelRoutingRepository routingRepository;

  @Mock
  private AiModelConfigCrypto crypto;

  private AiModelConfigService service;

  @BeforeEach
  void setUp() {
    service = new AiModelConfigService(configRepository, routingRepository, crypto);
  }

  @Test
  void activeConfigCanBeDeletedAndDoesNotChangeAnUnrelatedRoute() {
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(null, false, false, 3)));
    when(configRepository.findById(8L)).thenReturn(Optional.of(config(8L, "active")));
    when(configRepository.delete(8L)).thenReturn(1);

    service.deleteConfig(ownerAuth(), 8L);

    verify(configRepository).delete(8L);
    verify(routingRepository, never()).update(
        org.mockito.ArgumentMatchers.<Long>any(), anyBoolean(), anyBoolean(), anyInt(), anyLong());
  }

  @Test
  void deletingConfiguredFallbackClearsFallbackAndTurnsOffBothRoutingPolicies() {
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(12L, true, true, 5)));
    when(routingRepository.update(null, false, false, 5, 1L)).thenReturn(1);
    when(configRepository.findById(12L)).thenReturn(Optional.of(config(12L, "inactive")));
    when(configRepository.delete(12L)).thenReturn(1);

    service.deleteConfig(ownerAuth(), 12L);

    verify(routingRepository).update(isNull(), eq(false), eq(false), eq(5), eq(1L));
    verify(configRepository).delete(12L);
  }

  @Test
  void routingRevisionConflictPreventsDeletingReferencedConfig() {
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(12L, true, false, 5)));
    when(routingRepository.update(null, false, false, 5, 1L)).thenReturn(0);
    when(configRepository.findById(12L)).thenReturn(Optional.of(config(12L, "inactive")));

    assertThatThrownBy(() -> service.deleteConfig(ownerAuth(), 12L))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          org.assertj.core.api.Assertions.assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          org.assertj.core.api.Assertions.assertThat(exception.getCode())
              .isEqualTo("AI_REVIEW_ROUTING_REVISION_CONFLICT");
        });

    verify(configRepository, never()).delete(12L);
  }

  @Test
  void missingConfigIsNotDeleted() {
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(null, false, false, 1)));
    when(configRepository.findById(404L)).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.deleteConfig(ownerAuth(), 404L))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          org.assertj.core.api.Assertions.assertThat(exception.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
          org.assertj.core.api.Assertions.assertThat(exception.getCode()).isEqualTo("AI_MODEL_CONFIG_NOT_FOUND");
        });

    verify(configRepository, never()).delete(404L);
  }

  private static AiReviewModelRoutingRepository.RoutingRecord routing(
      Long fallbackConfigId, boolean fallbackOnFailure, boolean verifyWithFallback, int revision) {
    return new AiReviewModelRoutingRepository.RoutingRecord(
        1L, fallbackConfigId, fallbackOnFailure, verifyWithFallback, revision, null, null);
  }

  private static AiModelConfigRepository.AiModelConfigRecord config(long id, String status) {
    LocalDateTime now = LocalDateTime.of(2026, 11, 29, 12, 0);
    return new AiModelConfigRepository.AiModelConfigRecord(
        id, "provider", null, null, "https://api.example.com/v1", false, "model", "high",
        "responses", 3, "encrypted-key", "****key", status, 1L, 1L, "Owner", now, now);
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(1L, "owner", "Owner", List.of("owner"), List.of()), null);
  }
}
