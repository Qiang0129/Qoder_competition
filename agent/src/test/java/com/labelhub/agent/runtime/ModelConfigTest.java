package com.labelhub.agent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ModelConfigTest {

  @Test
  void toStringRedactsBaseUrlAndApiKey() {
    String baseUrl = "https://user:pass@api.example.com:8443/v1?token=querysecret&x=abc#fragsecret";
    ModelConfig config = new ModelConfig(baseUrl, true, "sk", "gpt-5.5", "high", "responses", 30_000L);

    String printed = config.toString();

    assertThat(printed)
        .contains("baseUrl=<redacted>")
        .contains("apiKey=<redacted>")
        .doesNotContain(baseUrl)
        .doesNotContain("api.example.com", "user", "pass", "querysecret", "fragsecret", "abc", "sk");
  }
}
