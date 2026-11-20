package com.labelhub.agent.zfr.assistant.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.runtime.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.plugin.PluginManager;
import com.labelhub.agent.zfr.runtime.tool.*;
import com.labelhub.agent.zfr.runtime.tool.intercept.ToolExecutionInterceptor;
import java.util.*;
import java.util.concurrent.CompletionStage;

/** 每轮独立装配已通过作用域的工具，插件不能授予额外权限。 */
public final class AssistantRuntimePlugins implements IToolRuntimePort, AutoCloseable {
  public static final List<String> DEFAULTS = List.of("core", "interaction", "skills", "proposals", "history", "review", "tool-output");
  private final PluginManager plugins;
  private final DefaultToolRuntime runtime;
  public AssistantRuntimePlugins(List<RuntimeTool> tools, List<String> enabled, ObjectMapper mapper,
      ToolAccessPolicy scope, List<ToolExecutionInterceptor> policies) {
    var registry = new InMemoryToolRegistry();
    List<PluginManager.Plugin> definitions = new ArrayList<>();
    for (String id : DEFAULTS) definitions.add(new PluginManager.Plugin() {
      public String id() { return id; }
      public List<String> dependencies() { return "core".equals(id) ? List.of() : List.of("core"); }
      public void start(PluginManager.Context context) {
        for (RuntimeTool tool : tools) if (group(tool.schema().name()).equals(id)) context.tool(tool);
      }
    });
    plugins = new PluginManager(registry, definitions);
    plugins.start(enabled);
    runtime = new DefaultToolRuntime(registry, mapper, scope, policies);
  }
  private static String group(String name) {
    return switch (name) {
      case "ask_user_question" -> "interaction";
      case "load_skill", "read_skill_resource", "propose_skill" -> "skills";
      case "propose_patches" -> "proposals";
      case "search_history", "read_history_event" -> "history";
      case "delegate_review", "subagent", "fork_agent" -> "review";
      case "read_tool_result" -> "tool-output";
      default -> "core";
    };
  }
  public List<String> activePlugins() { return plugins.active(); }
  public List<ToolSchema> schemas(ToolExecutionContext context) { return runtime.schemas(context); }
  public CompletionStage<ToolExecutionResult> execute(ToolCallBlock call, ToolExecutionContext context, CancellationToken token) {
    return runtime.execute(call, context, token);
  }
  public ToolCallPlan plan(ToolCallBlock call, ToolExecutionContext context, CancellationToken token) {
    return runtime.plan(call, context, token);
  }
  public void close() { plugins.close(); }
}
