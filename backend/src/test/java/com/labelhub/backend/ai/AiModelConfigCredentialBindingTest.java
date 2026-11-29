package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.labelhub.backend.auth.ApiException;
import com.labelhub.backend.auth.AuthenticatedUser;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

@ExtendWith(MockitoExtension.class)
class AiModelConfigCredentialBindingTest {

  private static final String STORED_CIPHERTEXT = "测试密文";
  private static final String STORED_KEY = "synthetic-stored-key";
  private static final String NEW_KEY = "synthetic-replacement-key";

  @Mock
  private AiModelConfigRepository repository;

  @Mock
  private AiReviewModelRoutingRepository routingRepository;

  @Mock
  private AiModelConfigCrypto crypto;

  private AiModelConfigService service;
  private HttpServer server;
  private String baseUrl;
  private final AtomicInteger providerCalls = new AtomicInteger();
  private final AtomicReference<String> authorization = new AtomicReference<>();
  private final AtomicReference<String> requestPath = new AtomicReference<>();
  private int providerStatus;

  @BeforeEach
  void setUp() throws IOException {
    service = new AiModelConfigService(repository, routingRepository, crypto);
    providerStatus = 200;
    // 仅本机模拟服务接收合成凭据，回归不访问供应商或正式数据库。
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", exchange -> {
      providerCalls.incrementAndGet();
      authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
      requestPath.set(exchange.getRequestURI().getPath());
      byte[] response = (providerStatus == 200
          ? "{\"data\":[{\"id\":\"test-model\"}]}"
          : "{\"message\":\"" + NEW_KEY + "\"}").getBytes(StandardCharsets.UTF_8);
      exchange.getResponseHeaders().set("Content-Type", "application/json");
      exchange.sendResponseHeaders(providerStatus, response.length);
      try (var stream = exchange.getResponseBody()) {
        stream.write(response);
      }
    });
    server.start();
    baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
  }

  @AfterEach
  void tearDown() {
    server.stop(0);
  }

  @Test
  void inactiveConfigUsesOnlyItsOwnStoredCredential() {
    when(repository.findById(2L)).thenReturn(Optional.of(config(2L, baseUrl, false)));
    when(crypto.decrypt(STORED_CIPHERTEXT)).thenReturn(STORED_KEY);

    AiModelModelsResponse response = service.listModels(ownerAuth(),
        new AiModelModelsRequest(baseUrl, false, null, "2"));

    assertThat(response.modelIds()).containsExactly("test-model");
    assertThat(authorization.get()).isEqualTo("Bearer " + STORED_KEY);
    assertThat(requestPath.get()).isEqualTo("/v1/models");
    verify(repository, never()).findActive();
    verify(crypto).decrypt(STORED_CIPHERTEXT);
  }

  @Test
  void explicitNewCredentialDoesNotDecryptStoredCredential() {
    when(repository.findById(2L)).thenReturn(Optional.of(config(2L, baseUrl + "/old", false)));

    service.listModels(ownerAuth(), new AiModelModelsRequest(baseUrl, false, NEW_KEY, "2"));

    assertThat(authorization.get()).isEqualTo("Bearer " + NEW_KEY);
    verify(repository, never()).findActive();
    verifyNoInteractions(crypto);
  }

  @Test
  void newConfigWithExplicitEndpointAndCredentialDoesNotReadSavedConfigs() {
    service.listModels(ownerAuth(), new AiModelModelsRequest(baseUrl, false, NEW_KEY, null));

    assertThat(authorization.get()).isEqualTo("Bearer " + NEW_KEY);
    verifyNoInteractions(repository, crypto);
  }

  @Test
  void unknownConfigIdDoesNotFallBackEvenWithExplicitCredential() {
    when(repository.findById(999L)).thenReturn(Optional.empty());

    assertApiError(() -> service.listModels(ownerAuth(),
        new AiModelModelsRequest(baseUrl, false, NEW_KEY, "999")),
        HttpStatus.NOT_FOUND, "AI_MODEL_CONFIG_NOT_FOUND");

    verify(repository, never()).findActive();
    verifyNoInteractions(crypto);
    assertThat(providerCalls.get()).isZero();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "default", "0", "-1", "1x", "9223372036854775808"})
  void invalidConfigIdIsRejectedBeforeCredentialAccess(String id) {
    assertApiError(() -> service.listModels(ownerAuth(),
        new AiModelModelsRequest(baseUrl, false, NEW_KEY, id)),
        HttpStatus.BAD_REQUEST, "INVALID_AI_MODEL_CONFIG_ID");

    verifyNoInteractions(repository, crypto);
    assertThat(providerCalls.get()).isZero();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "http://another-provider.example/v1",
      "https://127.0.0.1/v1",
      "http://127.0.0.1:1/v1",
      "http://127.0.0.1/v2"
  })
  void changedEndpointCannotReuseBoundStoredCredential(String changedUrl) {
    when(repository.findById(2L)).thenReturn(Optional.of(config(2L, baseUrl, false)));

    assertApiError(() -> service.listModels(ownerAuth(),
        new AiModelModelsRequest(changedUrl, false, null, "2")),
        HttpStatus.BAD_REQUEST, "AI_MODEL_API_KEY_REQUIRED");

    verify(repository, never()).findActive();
    verifyNoInteractions(crypto);
    assertThat(providerCalls.get()).isZero();
  }

  @Test
  void changedUrlModeCannotReuseBoundStoredCredential() {
    when(repository.findById(2L)).thenReturn(Optional.of(config(2L, baseUrl, false)));

    assertApiError(() -> service.listModels(ownerAuth(),
        new AiModelModelsRequest(baseUrl, true, null, "2")),
        HttpStatus.BAD_REQUEST, "AI_MODEL_API_KEY_REQUIRED");

    verifyNoInteractions(crypto);
    assertThat(providerCalls.get()).isZero();
  }

  @Test
  void legacyQueryCannotForwardActiveCredentialToAnotherEndpoint() {
    when(repository.findActive()).thenReturn(Optional.of(config(1L, baseUrl, false)));

    assertApiError(() -> service.listModels(ownerAuth(),
        new AiModelModelsRequest(baseUrl + "/different", false, null, null)),
        HttpStatus.BAD_REQUEST, "AI_MODEL_API_KEY_REQUIRED");

    verifyNoInteractions(crypto);
    assertThat(providerCalls.get()).isZero();
  }

  @Test
  void legacyNullQueryUsesActiveEndpointAndCredential() {
    when(repository.findActive()).thenReturn(Optional.of(config(1L, baseUrl, false)));
    when(crypto.decrypt(STORED_CIPHERTEXT)).thenReturn(STORED_KEY);

    service.listModels(ownerAuth(), null);

    assertThat(authorization.get()).isEqualTo("Bearer " + STORED_KEY);
    assertThat(requestPath.get()).isEqualTo("/v1/models");
  }

  @Test
  void legacySameEndpointAllowsTrailingSlashAndWhitespace() {
    when(repository.findActive()).thenReturn(Optional.of(config(1L, baseUrl, false)));
    when(crypto.decrypt(STORED_CIPHERTEXT)).thenReturn(STORED_KEY);

    service.listModels(ownerAuth(), new AiModelModelsRequest(" " + baseUrl + "/ ", false, null, null));

    assertThat(authorization.get()).isEqualTo("Bearer " + STORED_KEY);
  }

  @Test
  void newCredentialWithoutExplicitConfigOrEndpointDoesNotBorrowActiveEndpoint() {
    assertApiError(() -> service.listModels(ownerAuth(),
        new AiModelModelsRequest(null, null, NEW_KEY, null)),
        HttpStatus.BAD_REQUEST, "AI_MODEL_CONFIG_REQUIRED");

    verifyNoInteractions(repository, crypto);
    assertThat(providerCalls.get()).isZero();
  }

  @Test
  void updateCannotMoveSavedCredentialToAnotherEndpoint() {
    when(repository.findById(2L)).thenReturn(Optional.of(config(2L, baseUrl, false)));

    assertApiError(() -> service.updateConfig(ownerAuth(), 2L,
        configRequest(baseUrl + "/different", false, null)),
        HttpStatus.BAD_REQUEST, "AI_MODEL_API_KEY_REQUIRED");

    verifyNoInteractions(crypto);
    verify(repository, never()).update(anyLong(), any(), any(), any(), any(), anyBoolean(), any(), any(),
        any(), anyInt(), any(), any(), anyLong());
  }

  @Test
  void updateCannotChangeUrlModeWithSavedCredential() {
    when(repository.findById(2L)).thenReturn(Optional.of(config(2L, baseUrl, false)));

    assertApiError(() -> service.updateConfig(ownerAuth(), 2L, configRequest(baseUrl, true, null)),
        HttpStatus.BAD_REQUEST, "AI_MODEL_API_KEY_REQUIRED");

    verifyNoInteractions(crypto);
  }

  @Test
  void legacySaveCannotMoveSavedCredentialToAnotherEndpoint() {
    when(repository.findActive()).thenReturn(Optional.of(config(1L, baseUrl, false)));

    assertApiError(() -> service.saveConfig(ownerAuth(), configRequest(baseUrl + "/different", false, null)),
        HttpStatus.BAD_REQUEST, "AI_MODEL_API_KEY_REQUIRED");

    verifyNoInteractions(crypto);
    verify(repository, never()).updateActive(anyLong(), any(), any(), any(), any(), anyBoolean(), any(), any(),
        any(), anyInt(), any(), any(), anyLong());
  }

  @Test
  void updateMetadataKeepsCredentialOnSameEndpoint() {
    when(repository.findById(2L)).thenReturn(Optional.of(config(2L, baseUrl, false)));
    when(repository.update(2L, "测试供应商", null, null, baseUrl, false, "new-model", "high", "responses",
        4, STORED_CIPHERTEXT, "****test", 1L)).thenReturn(1);

    service.updateConfig(ownerAuth(), 2L, configRequest(baseUrl + "/", false, null));

    verify(repository).update(2L, "测试供应商", null, null, baseUrl, false, "new-model", "high", "responses",
        4, STORED_CIPHERTEXT, "****test", 1L);
    verifyNoInteractions(crypto);
  }

  @Test
  void legacySaveMetadataKeepsCredentialOnSameEndpoint() {
    when(repository.findActive()).thenReturn(Optional.of(config(1L, baseUrl, false)));
    when(repository.updateActive(1L, "测试供应商", null, null, baseUrl, false, "new-model", "high", "responses",
        4, STORED_CIPHERTEXT, "****test", 1L)).thenReturn(1);

    service.saveConfig(ownerAuth(), configRequest(baseUrl, false, null));

    verify(repository).updateActive(1L, "测试供应商", null, null, baseUrl, false, "new-model", "high", "responses",
        4, STORED_CIPHERTEXT, "****test", 1L);
    verifyNoInteractions(crypto);
  }

  @Test
  void updateAllowsNewEndpointOnlyWithExplicitReplacementCredential() {
    when(repository.findById(2L)).thenReturn(Optional.of(config(2L, baseUrl + "/old", false)));
    when(crypto.encrypt(NEW_KEY)).thenReturn("replacement-ciphertext");
    when(repository.update(2L, "测试供应商", null, null, baseUrl, false, "new-model", "high", "responses",
        4, "replacement-ciphertext", "synthe...-key", 1L)).thenReturn(1);

    service.updateConfig(ownerAuth(), 2L, configRequest(baseUrl, false, NEW_KEY));

    verify(crypto).encrypt(NEW_KEY);
    verify(crypto, never()).decrypt(any());
  }

  @Test
  void providerErrorDoesNotReturnProviderBodyOrCredential() {
    providerStatus = 401;

    assertThatThrownBy(() -> service.listModels(ownerAuth(),
        new AiModelModelsRequest(baseUrl, false, NEW_KEY, null)))
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_GATEWAY);
          assertThat(exception.getCode()).isEqualTo("AI_MODEL_LIST_FAILED");
          assertThat(exception.getMessage()).doesNotContain(NEW_KEY);
        });
  }

  private void assertApiError(Runnable action, HttpStatus status, String code) {
    assertThatThrownBy(action::run).isInstanceOfSatisfying(ApiException.class, exception -> {
      assertThat(exception.getStatus()).isEqualTo(status);
      assertThat(exception.getCode()).isEqualTo(code);
    });
  }

  private AiModelConfigRequest configRequest(String endpoint, boolean useFullUrl, String key) {
    return new AiModelConfigRequest("测试供应商", null, null, endpoint, useFullUrl,
        "new-model", "high", "responses", 4, key);
  }

  private AiModelConfigRepository.AiModelConfigRecord config(long id, String endpoint, boolean useFullUrl) {
    LocalDateTime time = LocalDateTime.of(2026, 11, 25, 12, 0);
    return new AiModelConfigRepository.AiModelConfigRecord(id, "原供应商", null, null,
        endpoint, useFullUrl, "old-model", "high", "responses", 3,
        STORED_CIPHERTEXT, "****test", id == 1L ? "active" : "inactive", 1L, 1L,
        "Owner", time, time);
  }

  private UsernamePasswordAuthenticationToken ownerAuth() {
    return new UsernamePasswordAuthenticationToken(
        new AuthenticatedUser(1L, "owner", "Owner", List.of("owner"), List.of()), null);
  }
}
