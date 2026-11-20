package com.labelhub.backend.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.backend.auth.ApiException;
import java.time.LocalDateTime;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;

@ExtendWith(MockitoExtension.class)
class AiReviewEvaluationEnvironmentTest {

  @Mock
  private AiModelConfigRepository modelConfigRepository;

  private AiReviewEvaluationEnvironment environment;

  @BeforeEach
  void setUp() {
    environment = new AiReviewEvaluationEnvironment(modelConfigRepository, new ObjectMapper());
  }

  @Test
  void captureSanitizesValidEndpointRemovingCredentialsQueryAndFragment() {
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        "https://user:secret@example.com/v1/a%2Fb?token=1#frag", true)));

    JsonNode primary = environment.capture().path("primary");

    assertThat(primary.path("endpoint").asText()).isEqualTo("https://example.com/v1/a%2Fb");
  }

  @Test
  void captureBuildsResponsesPathWhenNotFullUrl() {
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        "https://user:secret@example.com/v1/", false)));

    JsonNode primary = environment.capture().path("primary");

    assertThat(primary.path("endpoint").asText()).isEqualTo("https://example.com/v1/responses");
  }

  @Test
  void capturePreservesIpv6HostAndPort() {
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        "https://[2001:db8::1]:8443/v1", true)));

    JsonNode primary = environment.capture().path("primary");

    assertThat(primary.path("endpoint").asText()).isEqualTo("https://[2001:db8::1]:8443/v1");
  }

  @Test
  void captureRejectsInvalidUrlWithCredentialsWithoutLeaking() {
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        "https://user:secret@", true)));

    assertThatThrownBy(() -> environment.capture())
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
          assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_ENDPOINT");
          assertThat(exception.getMessage())
              .doesNotContain("secret")
              .doesNotContain("https://");
          assertThat(exception.getCause()).isNull();
        });
  }

  @Test
  void captureRejectsNonHttpScheme() {
    when(modelConfigRepository.findActive()).thenReturn(Optional.of(config(
        "ftp://example.com/v1", true)));

    assertThatThrownBy(() -> environment.capture())
        .isInstanceOfSatisfying(ApiException.class, exception -> {
          assertThat(exception.getCode()).isEqualTo("INVALID_AI_REVIEW_ENDPOINT");
          assertThat(exception.getCause()).isNull();
        });
  }

  private static AiModelConfigRepository.AiModelConfigRecord config(
      String apiBaseUrl, boolean useFullUrl) {
    return new AiModelConfigRepository.AiModelConfigRecord(
        1L,
        "anthropic",
        null,
        null,
        apiBaseUrl,
        useFullUrl,
        "claude-fable-5-1",
        "high",
        "responses",
        2,
        "encrypted-key",
        "sk-ant-masked",
        "active",
        1L,
        1L,
        "owner",
        LocalDateTime.of(2026, 11, 20, 10, 0),
        LocalDateTime.of(2026, 11, 20, 10, 0));
  }
}
