package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import java.util.List;
import java.util.Optional;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AiReviewModelRoutingServiceTest {

  @Mock
  private AiReviewModelRoutingRepository routingRepository;

  @Mock
  private AiModelConfigRepository modelConfigRepository;

  @Mock
  private AiModelConfigCrypto crypto;

  private AiReviewModelRoutingService service;

  @BeforeEach
  void setUp() {
    service = new AiReviewModelRoutingService(
        routingRepository, modelConfigRepository, crypto, new ObjectMapper());
  }

  @Test
  void getRoutingAllowsOwnerAndAiReviewer() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));

    service.getRouting(ownerAuth());
    service.getRouting(aiReviewerAuth());

    assertForbidden(() -> service.getRouting(systemAgentAuth()));
    assertForbidden(() -> service.getRouting(labelerAuth()));
  }

  @Test
  void updateRoutingAllowsOwnerAndAiReviewer() {
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(routingRepository.update(any(), anyBoolean(), anyBoolean(), anyInt(), anyLong())).thenReturn(1);
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 2)));

    service.updateRouting(ownerAuth(), request(null, false, false, 1));
    service.updateRouting(aiReviewerAuth(), request(null, false, false, 1));

    assertForbidden(() -> service.updateRouting(systemAgentAuth(), request(null, false, false, 1)));
    assertForbidden(() -> service.updateRouting(labelerAuth(), request(null, false, false, 1)));
  }

  @Test
  void runtimeAllowsOnlySystemAgent() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(activeConfig()));
    when(crypto.decrypt("encrypted-primary")).thenReturn("primary-key");

    service.getRuntimeConfig(systemAgentAuth());

    assertForbidden(() -> service.getRuntimeConfig(ownerAuth()));
    assertForbidden(() -> service.getRuntimeConfig(aiReviewerAuth()));
  }

  @Test
  void getRoutingReturnsDefaultsWhenAllDisabled() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));

    AiReviewModelRoutingResponse response = service.getRouting(ownerAuth());

    assertThat(response.fallbackConfigId()).isNull();
    assertThat(response.fallbackModelName()).isNull();
    assertThat(response.fallbackOnFailure()).isFalse();
    assertThat(response.verifyWithFallback()).isFalse();
    assertThat(response.revision()).isEqualTo(1);
  }

  @Test
  void runtimeReturnsNullFallbackWhenDisabled() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(activeConfig()));
    when(crypto.decrypt("encrypted-primary")).thenReturn("primary-key");

    AiReviewModelRoutingRuntimeResponse response = service.getRuntimeConfig(systemAgentAuth());

    assertThat(response.policy().policyVersion()).isEqualTo("route-policy-v1");
    assertThat(response.policy().revision()).isEqualTo(1);
    assertThat(response.policy().fallbackOnFailure()).isFalse();
    assertThat(response.policy().verifyWithFallback()).isFalse();
    assertThat(response.fallback()).isNull();
    assertThat(response.primary().configId()).isEqualTo("9");
    assertThat(response.primary().apiKey()).isEqualTo("primary-key");
  }

  @Test
  void updateRoutingAcceptsValidInactiveFallback() {
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findById(7L)).thenReturn(Optional.of(inactiveConfig(7L)));
    when(routingRepository.update(any(), anyBoolean(), anyBoolean(), anyInt(), anyLong())).thenReturn(1);
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, 7L, true, false, 2)));

    AiReviewModelRoutingResponse response = service.updateRouting(ownerAuth(), request("7", true, false, 1));

    verify(routingRepository).update(7L, true, false, 1, 1L);
    assertThat(response.fallbackConfigId()).isEqualTo("7");
    assertThat(response.fallbackModelName()).isEqualTo("model-7");
    assertThat(response.fallbackOnFailure()).isTrue();
    assertThat(response.verifyWithFallback()).isFalse();
    assertThat(response.revision()).isEqualTo(2);
  }

  @Test
  void updateRoutingRechecksFallbackAfterAcquiringLock() {
    when(modelConfigRepository.findById(7L))
        .thenReturn(Optional.of(inactiveConfig(7L)))
        .thenReturn(Optional.empty());
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));

    assertInvalidRouting(() -> service.updateRouting(ownerAuth(), request("7", true, false, 1)));

    verify(routingRepository, never()).update(any(), anyBoolean(), anyBoolean(), anyInt(), anyLong());
  }

  @Test
  void runtimeReturnsDecryptedFallbackWhenEnabled() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, 7L, true, false, 2)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(activeConfig()));
    when(modelConfigRepository.findById(7L)).thenReturn(Optional.of(inactiveConfig(7L)));
    when(crypto.decrypt("encrypted-primary")).thenReturn("primary-key");
    when(crypto.decrypt("encrypted-fallback")).thenReturn("fallback-key");

    AiReviewModelRoutingRuntimeResponse response = service.getRuntimeConfig(systemAgentAuth());

    assertThat(response.primary().configId()).isEqualTo("9");
    assertThat(response.primary().apiKey()).isEqualTo("primary-key");
    assertThat(response.fallback().configId()).isEqualTo("7");
    assertThat(response.fallback().apiKey()).isEqualTo("fallback-key");
    assertThat(response.policy().revision()).isEqualTo(2);
    assertThat(response.policy().fallbackOnFailure()).isTrue();
  }

  @Test
  void updateRoutingRejectsFallbackWithoutEncryptedKey() {
    when(modelConfigRepository.findById(7L)).thenReturn(Optional.of(inactiveConfigNoKey(7L)));

    assertInvalidRouting(() -> service.updateRouting(ownerAuth(), request("7", true, false, 1)));
    verify(routingRepository, never()).findForUpdate();
  }

  @Test
  void runtimeConflictsWhenEnabledFallbackHasNoKey() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, 7L, true, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(activeConfig()));
    when(modelConfigRepository.findById(7L)).thenReturn(Optional.of(inactiveConfigNoKey(7L)));

    assertThatThrownBy(() -> service.getRuntimeConfig(systemAgentAuth()))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_ROUTING_CONFIG_INVALID");
        });
  }

  @Test
  void updateRoutingRejectsActiveConfigAsFallback() {
    when(modelConfigRepository.findById(9L)).thenReturn(Optional.of(activeConfig()));

    assertInvalidRouting(() -> service.updateRouting(ownerAuth(), request("9", true, false, 1)));
  }

  @Test
  void updateRoutingRejectsStaleRevision() {
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(1L, null, false, false, 3)));

    assertThatThrownBy(() -> service.updateRouting(ownerAuth(), request(null, false, false, 1)))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_ROUTING_REVISION_CONFLICT");
        });
    verify(routingRepository, never()).update(any(), anyBoolean(), anyBoolean(), anyInt(), anyLong());
  }

  @Test
  void updateRoutingConflictsWhenOptimisticUpdateReturnsZero() {
    when(routingRepository.findForUpdate()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(routingRepository.update(any(), anyBoolean(), anyBoolean(), anyInt(), anyLong())).thenReturn(0);

    assertThatThrownBy(() -> service.updateRouting(ownerAuth(), request(null, false, false, 1)))
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_ROUTING_REVISION_CONFLICT"));
  }

  @Test
  void updateRoutingRequiresStrictFields() {
    assertInvalidRouting(() -> service.updateRouting(ownerAuth(),
        new AiReviewModelRoutingRequest(null, null, false, 1)));
    assertInvalidRouting(() -> service.updateRouting(ownerAuth(),
        new AiReviewModelRoutingRequest(null, false, null, 1)));
    assertInvalidRouting(() -> service.updateRouting(ownerAuth(),
        new AiReviewModelRoutingRequest(null, false, false, null)));
    assertInvalidRouting(() -> service.updateRouting(ownerAuth(), request(null, false, false, 0)));
    assertInvalidRouting(() -> service.updateRouting(ownerAuth(), request(null, true, false, 1)));
    assertInvalidRouting(() -> service.updateRouting(ownerAuth(), request("abc", false, false, 1)));
    assertInvalidRouting(() -> service.updateRouting(ownerAuth(), request("0", false, false, 1)));
  }

  @Test
  void runtimePrimaryMissingIsConflictNotNotFound() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.empty());

    assertThatThrownBy(() -> service.getRuntimeConfig(systemAgentAuth()))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_ROUTING_CONFIG_INVALID");
        });
  }

  @Test
  void runtimeModelToStringRedactsApiKeyAndApiBaseUrl() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(activeConfig()));
    when(crypto.decrypt("encrypted-primary")).thenReturn("sk-super-secret-primary-key");

    AiReviewModelRoutingRuntimeResponse response = service.getRuntimeConfig(systemAgentAuth());

    assertThat(response.primary().apiKey()).isEqualTo("sk-super-secret-primary-key");
    assertThat(response.toString()).doesNotContain("sk-super-secret-primary-key");
    assertThat(response.primary().toString()).doesNotContain("sk-super-secret-primary-key");
    assertThat(response.primary().toString()).contains("apiKey=<redacted>");
    assertThat(response.primary().toString()).contains("apiBaseUrl=<configured>");
    assertThat(response.primary().toString()).doesNotContain("https://api.example.com");
  }

  @Test
  void runtimeModelToStringNeverLeaksShortKeyOrUrlCredentials() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "responses",
        "https://user:pass@api.example.com/v1/responses?token=urlsecret#frag", true)));
    when(crypto.decrypt("encrypted-primary")).thenReturn("abcd");

    AiReviewModelRoutingRuntimeResponse response = service.getRuntimeConfig(systemAgentAuth());

    assertThat(response.primary().apiKey()).isEqualTo("abcd");
    assertThat(response.primary().toString())
        .doesNotContain("abcd", "user", "pass", "urlsecret", "frag", "token=urlsecret");
    assertThat(response.toString())
        .doesNotContain("abcd", "user", "pass", "urlsecret", "frag");
  }

  @Test
  void environmentOmitsApiKeyAndSanitizesEndpoint() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "responses",
        "https://user:pass@api.example.com/v1/responses?token=abc#frag", true)));

    ObjectNode environment = service.environment();

    assertThat(environment.get("policyVersion").asText()).isEqualTo("route-policy-v1");
    assertThat(environment.get("revision").asInt()).isEqualTo(1);
    assertThat(environment.get("fallbackOnFailure").asBoolean()).isFalse();
    assertThat(environment.get("verifyWithFallback").asBoolean()).isFalse();
    assertThat(environment.get("fallback").isNull()).isTrue();

    ObjectNode primary = (ObjectNode) environment.get("primary");
    assertThat(primary.has("apiKey")).isFalse();
    assertThat(primary.has("timeout")).isFalse();
    assertThat(primary.get("configId").asText()).isEqualTo("9");
    assertThat(primary.get("endpoint").asText()).isEqualTo("https://api.example.com/v1/responses");
    assertThat(primary.get("useFullUrl").asBoolean()).isTrue();
    assertThat(primary.get("model").asText()).isEqualTo("model-9");
    assertThat(primary.get("reasoningEffort").asText()).isEqualTo("high");
    assertThat(primary.get("wireApi").asText()).isEqualTo("responses");
  }

  @Test
  void environmentAppendsResponsesWhenUseFullUrlIsFalse() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "responses", "https://api.example.com/v1", false)));

    ObjectNode environment = service.environment();

    assertThat(environment.get("primary").get("endpoint").asText())
        .isEqualTo("https://api.example.com/v1/responses");
  }

  @Test
  void environmentTrimsTrailingSlashesOnFullUrl() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "responses",
        "https://api.example.com/v1/responses///", true)));

    ObjectNode environment = service.environment();

    assertThat(environment.get("primary").get("endpoint").asText())
        .isEqualTo("https://api.example.com/v1/responses");
  }

  @Test
  void environmentTrimsTrailingSlashOnRootUrl() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "responses", "https://api.example.com/", true)));

    ObjectNode environment = service.environment();

    assertThat(environment.get("primary").get("endpoint").asText())
        .isEqualTo("https://api.example.com");
  }

  @Test
  void environmentKeepsPercentEncodedPath() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "responses",
        "https://api.example.com/v1/responses%2Fitem", true)));

    ObjectNode environment = service.environment();

    assertThat(environment.get("primary").get("endpoint").asText())
        .isEqualTo("https://api.example.com/v1/responses%2Fitem");
  }

  @Test
  void environmentAppendsResponsesAfterTrimmingTrailingSlashesWhenUseFullUrlIsFalse() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "responses", "https://api.example.com/v1///", false)));

    ObjectNode environment = service.environment();

    assertThat(environment.get("primary").get("endpoint").asText())
        .isEqualTo("https://api.example.com/v1/responses");
  }

  @Test
  void environmentKeepsIpv6HostAndStripsUserinfo() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "responses",
        "https://user:pass@[::1]:8443/v1/responses?token=abc", true)));

    ObjectNode environment = service.environment();

    assertThat(environment.get("primary").get("endpoint").asText())
        .isEqualTo("https://[::1]:8443/v1/responses");
  }

  @Test
  void environmentFailsClosedOnUnsafeEndpointWithoutEchoingCredentials() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    for (String unsafe : List.of(
        "not-a-url?key=private",
        "ftp://example.com/v1",
        "https:///v1",
        "https://user:pass@/v1")) {
      when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
          9L, "active", "encrypted-primary", "responses", unsafe, true)));

      assertThatThrownBy(() -> service.environment())
          .isInstanceOfSatisfying(ApiException.class, exception -> {
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(exception.getCode()).isEqualTo("AI_REVIEW_ROUTING_CONFIG_INVALID");
            assertThat(exception.getMessage()).isEqualTo("model endpoint cannot be resolved safely");
            assertThat(exception).hasNoCause();
            assertThat(exception.getMessage()).doesNotContain("private", "ftp", "user", "pass");
          });
    }
  }

  @Test
  void runtimeRejectsPrimaryWithoutResponsesWireApi() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", "encrypted-primary", "chat", "https://api.example.com/v1", true)));

    assertConfigInvalid(() -> service.getRuntimeConfig(systemAgentAuth()));
  }

  @Test
  void runtimeRejectsPrimaryWithoutEncryptedKey() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        9L, "active", null, "responses", "https://api.example.com/v1", true)));

    assertConfigInvalid(() -> service.getRuntimeConfig(systemAgentAuth()));
  }

  @Test
  void runtimeRejectsEmptyDecryptedApiKey() {
    when(routingRepository.find()).thenReturn(Optional.of(routing(1L, null, false, false, 1)));
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(activeConfig()));
    when(crypto.decrypt("encrypted-primary")).thenReturn("");

    assertConfigInvalid(() -> service.getRuntimeConfig(systemAgentAuth()));
  }

  private void assertInvalidRouting(ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
          assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_ROUTING");
        });
  }

  private static void assertConfigInvalid(ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
          assertThat(exception.getCode()).isEqualTo("AI_REVIEW_ROUTING_CONFIG_INVALID");
        });
  }

  private static void assertForbidden(ThrowingCallable action) {
    assertThatThrownBy(action)
        .isInstanceOfSatisfying(ApiException.class, exception ->
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.FORBIDDEN));
  }

  private static AiReviewModelRoutingRequest request(
      String fallbackConfigId, boolean fallbackOnFailure, boolean verifyWithFallback, int expectedRevision) {
    return new AiReviewModelRoutingRequest(
        fallbackConfigId, fallbackOnFailure, verifyWithFallback, expectedRevision);
  }

  private static AiReviewModelRoutingRepository.RoutingRecord routing(
      long id, Long fallbackConfigId, boolean fallbackOnFailure, boolean verifyWithFallback, int revision) {
    return new AiReviewModelRoutingRepository.RoutingRecord(
        id, fallbackConfigId, fallbackOnFailure, verifyWithFallback, revision, null, null);
  }

  private static AiModelConfigRepository.AiModelConfigRecord activeConfig() {
    return config(9L, "active", "encrypted-primary", "responses",
        "https://api.example.com/v1/responses", true);
  }

  private static AiModelConfigRepository.AiModelConfigRecord inactiveConfig(long id) {
    return config(id, "inactive", "encrypted-fallback", "responses",
        "https://fallback.example.com/v1/responses", true);
  }

  private static AiModelConfigRepository.AiModelConfigRecord inactiveConfigNoKey(long id) {
    return config(id, "inactive", null, "responses",
        "https://fallback.example.com/v1/responses", true);
  }

  private static AiModelConfigRepository.AiModelConfigRecord config(
      long id,
      String status,
      String encryptedApiKey,
      String wireApi,
      String apiBaseUrl,
      boolean useFullUrl) {
    return new AiModelConfigRepository.AiModelConfigRecord(
        id, "provider", null, null, apiBaseUrl, useFullUrl, "model-" + id,
        "high", wireApi, 3, encryptedApiKey, "mask", status,
        null, null, null, null, null);
  }

  private static UsernamePasswordAuthenticationToken ownerAuth() {
    return auth(1L, "owner");
  }

  private static UsernamePasswordAuthenticationToken aiReviewerAuth() {
    return auth(2L, "ai_reviewer");
  }

  private static UsernamePasswordAuthenticationToken systemAgentAuth() {
    return auth(9L, "system_agent");
  }

  private static UsernamePasswordAuthenticationToken labelerAuth() {
    return auth(3L, "labeler");
  }

  private static UsernamePasswordAuthenticationToken auth(long id, String role) {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(id, role, role, List.of(role), List.of()), null);
  }
}
