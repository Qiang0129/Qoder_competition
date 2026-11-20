package com.labelhub.agent.zfr.assistant;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.labelhub.agent.zfr.assistant.model.*;
import com.labelhub.agent.zfr.assistant.patch.*;
import com.labelhub.agent.zfr.assistant.permission.*;
import com.labelhub.agent.zfr.assistant.skill.*;
import com.labelhub.agent.zfr.assistant.tool.*;
import com.labelhub.agent.zfr.assistant.validation.AssistantAnswerValidator;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.runtime.*;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.tool.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.assertj.core.api.Assertions.*;

class AnnotationAssistanceTest {
  @TempDir Path root;
  private final ObjectMapper mapper = new ObjectMapper();
  private final ToolExecutionContext context = new ToolExecutionContext("main", "7", "session", 1, 1);
  private AssistantSkillCatalog catalog() {
    var properties = new AgentZfrProperties(); properties.getZfr().setSkillsDir(root.toString());
    return new AssistantSkillCatalog(properties);
  }
  private AssignmentSnapshot snapshot(String mode, String status) throws Exception {
    return AssignmentSnapshot.from(new AssistantChatRequest("1", "2", "task", "3", "text", status,
        true, "7", "session", "check", List.of(),
        mapper.readTree("{\"text\":\"The answer omits the second step.\",\"media_url\":\"https://private\",\"nested\":{\"a/b\":\"quoted source\"}}"),
        mapper.readTree("[{\"fieldName\":\"rating\",\"label\":\"评分\",\"kind\":\"text\",\"description\":\"Use evidence before rating\"}]"),
        mapper.createObjectNode(), mapper.createObjectNode(), List.of("read", "interact", "propose", "review", "history", "skill"), mode,
        mapper.createObjectNode().put("returned", true).put("reason", "Fix rating")));
  }
  private void teamFiles() throws Exception {
    Files.createDirectories(root.resolve("qa/references"));
    Files.writeString(root.resolve("qa/SKILL.md"), "---\nname: qa\ndescription: rating\n---\nUse evidence before rating");
    Files.writeString(root.resolve("qa/references/rating.md"), "---\ndescription: rating examples\nfields: rating,评分\n---\nMissing steps reduce completeness.");
    Files.writeString(root.resolve("qa/references/comment.md"), "---\ndescription: comment examples\nfields: comment\n---\nExplain the problem.");
  }
  @Test void loadsOnlyMatchingFieldResourceAndRejectsTraversalAndOtherOwners() throws Exception {
    teamFiles(); var catalog = catalog();
    var index = catalog.resources("qa", "7", "rating", "评分");
    assertThat(index).extracting(AssistantSkillCatalog.ResourceSummary::path).containsExactly("references/rating.md");
    assertThat(catalog.resource("qa", "7", index.get(0).path(), "rating", "评分").content()).contains("Missing steps");
    assertThatThrownBy(() -> catalog.resource("qa", "7", "../SKILL.md", "rating", "评分")).isInstanceOf(AssistantSkillException.class);
    assertThatThrownBy(() -> catalog.resource("qa", "7", "references/comment.md", "rating", "评分")).isInstanceOf(AssistantSkillException.class);
    catalog.save("7", "mine", "d", "", "body", "missing");
    assertThatThrownBy(() -> catalog.resources("mine", "8", "rating", "")).isInstanceOf(AssistantSkillException.class);
    var tool = new LoadSkillTool(snapshot("basic", "claimed"), mapper, catalog, "7");
    var args = mapper.createObjectNode().put("name", "qa").put("fieldName", "unknown");
    assertThatThrownBy(() -> tool.validateArguments(args)).isInstanceOf(IllegalArgumentException.class);
    args.put("fieldName", "rating"); tool.validateArguments(args);
    var output = tool.execute("id", args, context, new CancellationSource().token()).toCompletableFuture().join();
    assertThat(((TextBlock) output.content().get(0)).text()).contains("references/rating.md").doesNotContain("Missing steps");
  }
  @Test void rejectsOversizeAndLinkedResource() throws Exception {
    teamFiles(); var catalog = catalog();
    Files.writeString(root.resolve("qa/references/rating.md"), "x".repeat(17000));
    assertThatThrownBy(() -> catalog.resource("qa", "7", "references/rating.md", "rating", "评分")).isInstanceOf(AssistantSkillException.class);
  }
  @Test void rejectsLinkedResourceWhenPlatformSupportsLinks() throws Exception {
    teamFiles(); var catalog = catalog();
    Path external = root.resolve("outside.md"); Files.writeString(external, "outside");
    Path link = root.resolve("qa/references/link.md");
    try { Files.createSymbolicLink(link, external); }
    catch (java.io.IOException | UnsupportedOperationException noPrivilege) {
      org.junit.jupiter.api.Assumptions.assumeTrue(false, "当前 Windows 未授权创建符号链接");
    }
    assertThatThrownBy(() -> catalog.resource("qa", "7", "references/link.md", "rating", "评分")).isInstanceOf(AssistantSkillException.class);
  }
  @Test void verifiesQuotesPointersAndRuleVersionsWithoutTreatingInferenceAsEvidence() throws Exception {
    teamFiles(); var catalog = catalog(); var snapshot = snapshot("basic", "claimed");
    var evidence = mapper.createObjectNode().put("status", "quoted").put("sourcePointer", "/text").put("quote", "omits the second step");
    assertThat(AssistantEvidence.evidence(evidence, snapshot, mapper).path("sourceMatched").asBoolean()).isTrue();
    evidence.put("quote", "invented");
    assertThatThrownBy(() -> AssistantEvidence.evidence(evidence, snapshot, mapper)).isInstanceOf(IllegalArgumentException.class);
    evidence.put("sourcePointer", "/media_url").put("quote", "[masked media url]");
    assertThatThrownBy(() -> AssistantEvidence.evidence(evidence, snapshot, mapper)).isInstanceOf(IllegalArgumentException.class);
    evidence.put("sourcePointer", "/nested/a~1b").put("quote", "quoted source");
    assertThat(AssistantEvidence.evidence(evidence, snapshot, mapper).path("sourceMatched").asBoolean()).isTrue();
    assertThat(AssistantEvidence.evidence(mapper.createObjectNode().put("status", "insufficient"), snapshot, mapper).has("sourceMatched")).isFalse();
    var field = snapshot.fields().get(0);
    var rule = mapper.createObjectNode().put("kind", "skill").put("skillName", "qa").put("path", "references/rating.md")
        .put("version", catalog.resource("qa", "7", "references/rating.md", "rating", "评分").summary().version())
        .put("quote", "Missing steps reduce completeness.");
    assertThat(AssistantEvidence.rule(rule, field, "rating", catalog, "7", mapper).path("sourceMatched").asBoolean()).isTrue();
    Files.writeString(root.resolve("qa/references/rating.md"), Files.readString(root.resolve("qa/references/rating.md")) + " changed");
    assertThatThrownBy(() -> AssistantEvidence.rule(rule, field, "rating", catalog, "7", mapper)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("版本");
    rule.removeAll(); rule.put("kind", "field").put("quote", "Use evidence before rating");
    assertThat(AssistantEvidence.rule(rule, field, "rating", catalog, "7", mapper).path("sourceMatched").asBoolean()).isTrue();
    rule.put("quote", "made up");
    assertThatThrownBy(() -> AssistantEvidence.rule(rule, field, "rating", catalog, "7", mapper)).isInstanceOf(IllegalArgumentException.class);
  }
  @Test void proposalCarriesCheckedEvidenceAndInvalidQuoteNeverReachesCard() throws Exception {
    var emitted = new AtomicReference<AssistantPatchProposal>();
    var tool = new ProposePatchesTool(snapshot("basic", "claimed"), mapper, emitted::set, catalog(), "7");
    ObjectNode args = mapper.createObjectNode().put("summary", "Fix rating");
    ObjectNode patch = args.putArray("patches").addObject().put("fieldPath", "rating").put("value", "中").put("reason", "Missing steps");
    patch.putObject("evidence").put("status", "quoted").put("sourcePointer", "/text").put("quote", "omits the second step");
    tool.validateArguments(args);
    assertThat(tool.execute("id", args, context, new CancellationSource().token()).toCompletableFuture().join().isError()).isFalse();
    assertThat(emitted.get().items().get(0).evidence().path("sourceMatched").asBoolean()).isTrue();
    emitted.set(null); ((ObjectNode)patch.path("evidence")).put("quote", "fabricated");
    assertThat(tool.execute("id2", args, context, new CancellationSource().token()).toCompletableFuture().join().isError()).isTrue();
    assertThat(emitted.get()).isNull();
  }
  @Test void basicTaskBlocksEvenManuallyRequestedReviewAndScopeCannotExpandOnRefresh() throws Exception {
    teamFiles(); var snapshot = snapshot("basic", "returned");
    var scope = AssistantToolScope.main("chat", AssistantPermissionPolicy.of(List.of("read", "propose", "review", "history", "skill")));
    RuntimeTool extra = new RuntimeTool() {
      public ToolSchema schema() { return new ToolSchema("delegate_review", "review", mapper.createObjectNode()); }
      public boolean isAvailable(ToolExecutionContext c) { return true; }
      public void validateArguments(JsonNode args) {}
      public java.util.concurrent.CompletionStage<ToolExecutionResult> execute(String id, JsonNode args, ToolExecutionContext c, CancellationToken token) { throw new AssertionError("must not execute"); }
    };
    var runtime = AssistantTools.createRuntime(snapshot, mapper, new AssistantAnswerValidator(mapper), catalog(), null,
        null, 1000, scope, p -> {}, null, null, "7", "session", List.of(extra));
    assertThat(runtime.schemas(context)).extracting(ToolSchema::name).contains("read_skill_resource", "get_rework_feedback", "propose_patches")
        .doesNotContain("delegate_review", "subagent", "fork_agent", "search_history", "propose_skill");
    assertThat(runtime.execute(new ToolCallBlock("id", "delegate_review", "{}"), context, new CancellationSource().token()).toCompletableFuture().join().isError()).isTrue();
    var basic = scope.forTaskMode("basic");
    assertThat(basic.forTaskMode("review").allows("delegate_review")).isFalse();
    var child = basic.narrowed("subagent:spec", List.of("read_skill_resource", "propose_patches", "delegate_review"));
    assertThat(child.allows("read_skill_resource")).isTrue();
    assertThat(child.allows("propose_patches")).isFalse(); assertThat(child.allows("delegate_review")).isFalse();
    var reviewRuntime = AssistantTools.createRuntime(snapshot("review", "claimed"), mapper, new AssistantAnswerValidator(mapper), catalog(), null,
        null, 1000, scope, p -> {}, null, null, "7", "session", List.of(extra));
    assertThat(reviewRuntime.schemas(context)).extracting(ToolSchema::name).contains("delegate_review").doesNotContain("get_rework_feedback");
    assertThat(snapshot("review", "claimed").rework()).isEmpty();
  }
}
