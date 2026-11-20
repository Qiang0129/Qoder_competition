package com.labelhub.agent.zfr.runtime.plugin;

import com.labelhub.agent.zfr.runtime.tool.*;
import java.util.*;

/** 配置驱动的进程内能力装配；依赖先启动、失败回滚、逆序释放，不加载任意外部代码。 */
public final class PluginManager implements AutoCloseable {
  public interface Plugin {
    String id();
    default List<String> dependencies() { return List.of(); }
    void start(Context context);
  }
  public static final class Context {
    private final InMemoryToolRegistry tools;
    private final Map<Class<?>, Object> services;
    private final List<AutoCloseable> resources = new ArrayList<>();
    Context(InMemoryToolRegistry tools, Map<Class<?>, Object> services) { this.tools = tools; this.services = services; }
    public void tool(RuntimeTool tool) { manage(tools.register(tool)); }
    /** 注册工厂或端口；已由 Spring 管理的资源只撤销注册，避免重复关闭。 */
    public <T> void service(Class<T> type, T value) {
      if (services.putIfAbsent(type, Objects.requireNonNull(value)) != null) throw new IllegalArgumentException("Duplicate service: " + type.getName());
      manage(() -> services.remove(type, value));
    }
    public <T extends AutoCloseable> T manage(T resource) { resources.add(Objects.requireNonNull(resource)); return resource; }
    void close() {
      RuntimeException failure = null;
      for (int i = resources.size() - 1; i >= 0; i--) {
        try { resources.get(i).close(); }
        catch (Exception e) { if (failure == null) failure = new IllegalStateException("Plugin cleanup failed", e); else failure.addSuppressed(e); }
      }
      resources.clear();
      if (failure != null) throw failure;
    }
  }
  private final Map<String, Plugin> catalog = new LinkedHashMap<>();
  private final Map<String, Context> active = new LinkedHashMap<>();
  private final Map<Class<?>, Object> services = new LinkedHashMap<>();
  private final InMemoryToolRegistry tools;
  public PluginManager(InMemoryToolRegistry tools, List<Plugin> plugins) {
    this.tools = Objects.requireNonNull(tools);
    for (Plugin plugin : plugins) if (catalog.putIfAbsent(plugin.id(), plugin) != null)
      throw new IllegalArgumentException("Duplicate plugin: " + plugin.id());
  }
  public synchronized void start(List<String> configured) {
    try { for (String id : configured) load(id, new LinkedHashSet<>()); }
    catch (RuntimeException | Error failure) {
      try { close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    }
  }
  private void load(String id, Set<String> visiting) {
    if (active.containsKey(id)) return;
    Plugin plugin = catalog.get(id);
    if (plugin == null) throw new IllegalArgumentException("Unknown plugin: " + id);
    if (!visiting.add(id)) throw new IllegalArgumentException("Plugin dependency cycle: " + id);
    for (String dependency : plugin.dependencies()) load(dependency, visiting);
    Context context = new Context(tools, services);
    try { plugin.start(context); active.put(id, context); }
    catch (RuntimeException | Error failure) {
      try { context.close(); } catch (RuntimeException cleanup) { failure.addSuppressed(cleanup); }
      throw failure;
    } finally { visiting.remove(id); }
  }
  public synchronized List<String> active() { return List.copyOf(active.keySet()); }
  public synchronized <T> Optional<T> service(Class<T> type) { return Optional.ofNullable(type.cast(services.get(type))); }
  @Override public synchronized void close() {
    List<Context> contexts = new ArrayList<>(active.values()); active.clear();
    RuntimeException failure = null;
    for (int i = contexts.size() - 1; i >= 0; i--) {
      try { contexts.get(i).close(); }
      catch (RuntimeException e) { if (failure == null) failure = e; else failure.addSuppressed(e); }
    }
    if (failure != null) throw failure;
  }
}
