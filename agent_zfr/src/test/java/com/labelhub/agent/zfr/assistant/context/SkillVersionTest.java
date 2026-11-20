package com.labelhub.agent.zfr.assistant.context;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.skill.*;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.runtime.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.session.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class SkillVersionTest {
  @TempDir Path root;
  private AssistantSkillCatalog catalog() {
    var properties = new AgentZfrProperties(); properties.getZfr().setSkillsDir(root.toString());
    return new AssistantSkillCatalog(properties);
  }
  @Test void createUpdateRejectStaleAndMissingVersionsAndKeepOwnerIsolation() {
    var catalog = catalog();
    catalog.save("7", "test", "desc", "when", "first", "missing");
    var first = catalog.load("test", "7").orElseThrow();
    assertThat(first.version()).matches("[a-f0-9]{64}");
    assertThat(catalog.load("test", "8")).isEmpty();
    assertThatThrownBy(() -> catalog.save("7", "test", "desc", "", "overwrite", "missing"))
        .isInstanceOf(AssistantSkillException.class);
    assertThatThrownBy(() -> catalog.save("7", "test", "desc", "", "overwrite", null))
        .isInstanceOf(AssistantSkillException.class);
    catalog.save("7", "test", "desc", "", "second", first.version());
    assertThatThrownBy(() -> catalog.save("7", "test", "desc", "", "stale", first.version()))
        .isInstanceOf(AssistantSkillException.class);
    assertThat(catalog.load("test", "7").orElseThrow().body().strip()).isEqualTo("second");
    assertThatThrownBy(() -> catalog.save("../8", "test", "d", "", "b", "missing"))
        .isInstanceOf(AssistantSkillException.class);
  }
  @Test void sameVersionConcurrentSavesAcrossCatalogInstancesHaveOneWinner() throws Exception {
    var first = catalog(); var second = catalog();
    first.save("7", "test", "desc", "", "start", "missing");
    String version = first.load("test", "7").orElseThrow().version();
    var workers = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
    try {
      java.util.function.Function<AssistantSkillCatalog, Callable<Boolean>> attempt = c -> () -> {
        start.await();
        try { c.save("7", "test", "desc", "", UUID.randomUUID().toString(), version); return true; }
        catch (AssistantSkillException conflict) { assertThat(conflict.kind()).isEqualTo(AssistantSkillException.Kind.CONFLICT); return false; }
      };
      var a = workers.submit(attempt.apply(first)); var b = workers.submit(attempt.apply(second)); start.countDown();
      assertThat(List.of(a.get(5, TimeUnit.SECONDS), b.get(5, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
    } finally { workers.shutdownNow(); }
  }
  @Test void byteChangesUpdateVersionAndDeletedSkillCannotBeRecreatedByStaleProposal() throws Exception {
    var catalog = catalog(); catalog.save("7", "test", "desc", "", "same", "missing");
    String before = catalog.load("test", "7").orElseThrow().version();
    var path = root.resolve("user/7/test/SKILL.md");
    Files.writeString(path, Files.readString(path).replace("\n", "\r\n"));
    assertThat(catalog.load("test", "7").orElseThrow().version()).isNotEqualTo(before);
    catalog.delete("7", "test");
    assertThatThrownBy(() -> catalog.save("7", "test", "desc", "", "stale", before)).isInstanceOf(AssistantSkillException.class);
    assertThat(catalog.load("test", "7")).isEmpty();
  }
  @Test void refreshesOnlyLoadedSkillsIncludingDeletionAndRecreation() {
    var catalog = catalog(); catalog.save("7", "used", "desc", "", "old", "missing");
    catalog.save("7", "unused", "desc", "", "not loaded", "missing");
    var initial = catalog.load("used", "7").orElseThrow();
    var hook = new SkillContextRefresh(catalog, new ObjectMapper(), "7", initial); var log = new SessionLog("s");
    var token = new CancellationSource().token();
    assertThat(hook.refresh(log, token)).isFalse();
    catalog.save("7", "used", "desc", "", "new rules", initial.version());
    assertThat(hook.refresh(log, token)).isTrue();
    assertThat(hook.refresh(log, token)).isFalse();
    assertThat(log.events()).hasSize(1);
    assertThat(log.events().get(0).data().toString()).contains("new rules").doesNotContain("not loaded");
    catalog.delete("7", "used"); assertThat(hook.refresh(log, token)).isTrue();
    assertThat(log.events().get(1).data().toString()).contains("已删除");
    catalog.save("7", "used", "desc", "", "recreated", "missing");
    assertThat(hook.refresh(log, token)).isTrue();
  }
  @Test void deleteAndSaveUseTheSameLockAndStaleSaveNeverResurrectsDeletedSkill() throws Exception {
    var first = catalog(); var second = catalog();
    first.save("7", "test", "desc", "", "start", "missing");
    String version = first.load("test", "7").orElseThrow().version();
    var workers = Executors.newFixedThreadPool(2); var start = new CountDownLatch(1);
    try {
      var save = workers.submit(() -> {
        start.await();
        try { first.save("7", "test", "desc", "", "updated", version); }
        catch (AssistantSkillException conflict) { assertThat(conflict.kind()).isEqualTo(AssistantSkillException.Kind.CONFLICT); }
        return true;
      });
      var delete = workers.submit(() -> { start.await(); second.delete("7", "test"); return true; });
      start.countDown(); save.get(5, TimeUnit.SECONDS); delete.get(5, TimeUnit.SECONDS);
      assertThat(first.load("test", "7")).isEmpty();
    } finally { workers.shutdownNow(); }
  }

}
