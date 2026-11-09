package com.labelhub.agent.zfr.runtime.tool;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * 内存工具注册表。
 * 支持动态注册与撤销；撤销注册不负责关闭工具资源或中断执行。
 */
public final class InMemoryToolRegistry {

  private final Map<String, RuntimeTool> tools = new LinkedHashMap<>();

  /** 创建空注册表。 */
  public InMemoryToolRegistry() {
  }

  public InMemoryToolRegistry(List<? extends RuntimeTool> definitions) {
    Objects.requireNonNull(definitions, "definitions");

    for (RuntimeTool tool : List.copyOf(definitions)) {
      register(tool);
    }
  }

  /** 注册工具，并返回撤销本次注册的句柄。 */
  public synchronized ToolRegistration register(RuntimeTool tool) {
    Objects.requireNonNull(tool, "tool");

    String name = Objects.requireNonNull(tool.schema(), "tool.schema").name();

    if (tools.containsKey(name)) {
      throw new IllegalArgumentException("Duplicate tool name: " + name);
    }

    tools.put(name, tool);

    return new ToolRegistration() {

      private boolean active = true;

      @Override
      public void close() {
        synchronized (InMemoryToolRegistry.this) {
          if (!active) {
            return;
          }

          active = false;

          // 只撤销自己登记的工具。
          if (tools.get(name) == tool) {
            tools.remove(name);
          }
        }
      }
    };
  }

  /** 根据工具名称查找具体工具。 */
  public synchronized Optional<RuntimeTool> lookup(String name) {
    Objects.requireNonNull(name, "name");

    return Optional.ofNullable(tools.get(name));
  }

  /** 按注册顺序返回当前工具的列表快照。 */
  public synchronized List<RuntimeTool> all() {
    return List.copyOf(tools.values());
  }
}
