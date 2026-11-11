package com.labelhub.agent.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgentRuntimeExceptionTest {

  @ParameterizedTest
  @ValueSource(strings = {
      AgentRuntimeException.CONFIG_INVALID,
      AgentRuntimeException.AUTH_FAILED,
      AgentRuntimeException.INPUT_TOO_LARGE
  })
  void permanentFailuresAreNotRetryable(String errorCode) {
    assertThat(new AgentRuntimeException(errorCode, "failed").retryable()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(strings = {
      AgentRuntimeException.RATE_LIMITED,
      AgentRuntimeException.TIMEOUT,
      AgentRuntimeException.MODEL_HTTP_ERROR,
      AgentRuntimeException.MODEL_UNAVAILABLE,
      AgentRuntimeException.EMPTY_OUTPUT,
      AgentRuntimeException.CALL_FAILED
  })
  void transientFailuresAreRetryable(String errorCode) {
    assertThat(new AgentRuntimeException(errorCode, "failed").retryable()).isTrue();
  }

  @Test
  void explicitRetryableOverridesErrorCodeDefault() {
    // 同一个 MODEL_HTTP_ERROR 下，400 不可重试而 500 可重试，由调用方按状态码显式指定。
    assertThat(new AgentRuntimeException(AgentRuntimeException.MODEL_HTTP_ERROR, "bad request", null, false).retryable())
        .isFalse();
    assertThat(new AgentRuntimeException(AgentRuntimeException.AUTH_FAILED, "temporary", null, true).retryable())
        .isTrue();
  }
}