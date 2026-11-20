package com.labelhub.agent.zfr.config;

import com.labelhub.agent.zfr.assistant.model.ModelRuntimeConfig;
import com.labelhub.agent.zfr.infrastructure.llm.ChatCompletionsRuntimeFactory;
import com.labelhub.agent.zfr.runtime.ILlmRuntimePort;
import com.labelhub.agent.zfr.runtime.context.*;
import com.labelhub.agent.zfr.runtime.plugin.PluginManager;
import com.labelhub.agent.zfr.runtime.telemetry.IRuntimeTelemetry;
import com.labelhub.agent.zfr.runtime.tool.InMemoryToolRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.function.Consumer;

/** 模型工厂、压缩工厂和监控端口统一装配；配置改变后重启，不提供运行中热替换。 */
@Component
public class RuntimeServicePlugins implements AutoCloseable {
  @FunctionalInterface public interface CompactionFactory {
    ContextCompactor create(ModelRuntimeConfig config, ILlmRuntimePort llm);
  }
  private final PluginManager manager;
  public RuntimeServicePlugins(AgentZfrProperties properties, ChatCompletionsRuntimeFactory models,
      IRuntimeTelemetry telemetry) {
    manager = new PluginManager(new InMemoryToolRegistry(), List.of(
        plugin("chat-completions", List.of(), c -> c.service(ChatCompletionsRuntimeFactory.class, models)),
        plugin("compaction", List.of("chat-completions"), c -> c.service(CompactionFactory.class, (config, llm) -> {
          var zfr = properties.getZfr();
          var budget = new ContextBudget(zfr.getContextWindowTokens(), zfr.getMaxOutputTokens(), 0.8);
          ContextSummarizer summarizer = zfr.isLlmCompaction()
              ? new LlmContextSummarizer(llm, "chat-completions", config.modelName(), zfr.getCompactionMaxTokens(), null) : null;
          return new ContextCompactor(budget, new TokenEstimator(), summarizer);
        })),
        plugin("telemetry", List.of(), c -> c.service(IRuntimeTelemetry.class, telemetry))));
    manager.start(properties.getZfr().getRuntimePlugins());
    if (manager.service(ChatCompletionsRuntimeFactory.class).isEmpty()) {
      manager.close(); throw new IllegalArgumentException("runtime-plugins requires chat-completions");
    }
  }
  private static PluginManager.Plugin plugin(String id, List<String> dependencies, Consumer<PluginManager.Context> start) {
    return new PluginManager.Plugin() {
      public String id() { return id; }
      public List<String> dependencies() { return dependencies; }
      public void start(PluginManager.Context context) { start.accept(context); }
    };
  }
  public ChatCompletionsRuntimeFactory models() { return manager.service(ChatCompletionsRuntimeFactory.class).orElseThrow(); }
  public ContextCompactor compaction(ModelRuntimeConfig config, ILlmRuntimePort llm) {
    return manager.service(CompactionFactory.class).map(factory -> factory.create(config, llm)).orElse(null);
  }
  public IRuntimeTelemetry telemetry() { return manager.service(IRuntimeTelemetry.class).orElse(IRuntimeTelemetry.NOOP); }
  public List<String> active() { return manager.active(); }
  @Override @PreDestroy public void close() { manager.close(); }
}
