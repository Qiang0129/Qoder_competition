package com.labelhub.agent.zfr.config;

import com.labelhub.agent.zfr.infrastructure.llm.ChatCompletionsRuntimeFactory;
import com.labelhub.agent.zfr.runtime.telemetry.IRuntimeTelemetry;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RuntimeServicePluginsTest {
  @Test void servicesCanBeDisabledAndSpringOwnedPortsAreNotClosedTwice() {
    var config = new AgentZfrProperties();
    config.getZfr().setRuntimePlugins(List.of("chat-completions"));
    var models = mock(ChatCompletionsRuntimeFactory.class);
    var telemetry = mock(IRuntimeTelemetry.class);
    var plugins = new RuntimeServicePlugins(config, models, telemetry);
    assertThat(plugins.models()).isSameAs(models);
    assertThat(plugins.compaction(null, null)).isNull();
    assertThat(plugins.telemetry()).isSameAs(IRuntimeTelemetry.NOOP);
    plugins.close();
    assertThat(plugins.active()).isEmpty();
    verifyNoInteractions(models, telemetry);
  }
  @Test void dependenciesEnableModelAndUnknownPluginsFailFast() {
    var config = new AgentZfrProperties();
    config.getZfr().setRuntimePlugins(List.of("compaction"));
    var models = mock(ChatCompletionsRuntimeFactory.class);
    try (var plugins = new Close(new RuntimeServicePlugins(config, models, IRuntimeTelemetry.NOOP))) {
      assertThat(plugins.value.active()).containsExactly("chat-completions", "compaction");
    }
    config.getZfr().setRuntimePlugins(List.of("missing"));
    assertThatThrownBy(() -> new RuntimeServicePlugins(config, models, IRuntimeTelemetry.NOOP)).hasMessageContaining("Unknown plugin");
  }
  private record Close(RuntimeServicePlugins value) implements AutoCloseable {
    public void close() { value.close(); }
  }
}
