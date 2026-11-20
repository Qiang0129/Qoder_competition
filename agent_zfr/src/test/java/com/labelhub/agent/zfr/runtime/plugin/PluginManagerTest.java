package com.labelhub.agent.zfr.runtime.plugin;

import com.labelhub.agent.zfr.runtime.tool.InMemoryToolRegistry;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class PluginManagerTest {
  @Test void startsDependenciesAndRollsBackPartialFailureInReverseOrder() {
    List<String> events = new ArrayList<>();
    PluginManager.Plugin core = new PluginManager.Plugin() {
      public String id() { return "core"; }
      public void start(PluginManager.Context c) { events.add("start-core"); c.manage(() -> events.add("close-core")); }
    };
    PluginManager.Plugin broken = new PluginManager.Plugin() {
      public String id() { return "broken"; }
      public List<String> dependencies() { return List.of("core"); }
      public void start(PluginManager.Context c) {
        events.add("start-broken"); c.manage(() -> events.add("close-broken")); throw new IllegalStateException("failed");
      }
    };
    var manager = new PluginManager(new InMemoryToolRegistry(), List.of(core, broken));
    assertThatThrownBy(() -> manager.start(List.of("broken"))).isInstanceOf(IllegalStateException.class);
    assertThat(events).containsExactly("start-core", "start-broken", "close-broken", "close-core");
    assertThat(manager.active()).isEmpty();
  }
  @Test void rejectsCyclesAndUnknownConfiguration() {
    PluginManager.Plugin cycle = new PluginManager.Plugin() {
      public String id() { return "a"; }
      public List<String> dependencies() { return List.of("a"); }
      public void start(PluginManager.Context context) { throw new AssertionError("must not start"); }
    };
    var manager = new PluginManager(new InMemoryToolRegistry(), List.of(cycle));
    assertThatThrownBy(() -> manager.start(List.of("a"))).hasMessageContaining("cycle");
    assertThatThrownBy(() -> manager.start(List.of("missing"))).hasMessageContaining("Unknown plugin");
  }
}
