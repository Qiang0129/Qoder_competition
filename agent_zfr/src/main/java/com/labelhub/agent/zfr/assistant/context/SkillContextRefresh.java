package com.labelhub.agent.zfr.assistant.context;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.assistant.skill.AssistantSkillCatalog;
import com.labelhub.agent.zfr.runtime.CancellationToken;
import com.labelhub.agent.zfr.runtime.context.ModelContextContributor;
import com.labelhub.agent.zfr.runtime.llm.*;
import com.labelhub.agent.zfr.runtime.session.*;
import com.labelhub.agent.zfr.runtime.tool.ToolExecutionContext;
import java.util.*;

/** 只刷新已加载规范；目录变化不会把所有正文灌进上下文。 */
public final class SkillContextRefresh implements ModelContextContributor {
  private final AssistantSkillCatalog catalog;
  private final ObjectMapper mapper;
  private final String owner;
  private final Map<String, String> loaded = new LinkedHashMap<>();
  private int scanned;
  public SkillContextRefresh(AssistantSkillCatalog catalog, ObjectMapper mapper, String owner,
      AssistantSkillCatalog.LoadedSkill initial) {
    this.catalog = catalog; this.mapper = mapper; this.owner = owner;
    if (initial != null) loaded.put(initial.summary().name(), initial.version());
  }
  public void contribute(SessionLog log, ToolExecutionContext context, CancellationToken token) {
    refresh(log, token);
  }
  public boolean refresh(SessionLog log, CancellationToken token) {
    for (var event : log.events()) {
      if (event.seq() < scanned) continue;
      if (event.data() instanceof SessionEventData.ToolResult result && !result.message().isError()
          && "load_skill".equals(result.message().source().name())) {
        for (var block : result.message().content()) if (block instanceof TextBlock text) {
          try {
            var json = mapper.readTree(text.text());
            if (json != null && json.hasNonNull("name") && json.hasNonNull("version"))
              loaded.put(json.get("name").asText(), json.get("version").asText());
          } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) { /* 旧日志或缩略结果没有版本。 */ }
        }
      }
      if (event.data() instanceof SessionEventData.DeveloperMessage developer
          && developer.message().id().startsWith("skill-live:")) {
        String[] parts = developer.message().id().split(":", 3);
        if (parts.length == 3) loaded.put(parts[1], parts[2]);
      }
    }
    scanned = log.size();
    boolean changed = false;
    for (String name : List.copyOf(loaded.keySet())) {
      token.throwIfCancelled();
      var latest = catalog.load(name, owner);
      String version = latest.map(AssistantSkillCatalog.LoadedSkill::version).orElse("missing");
      if (version.equals(loaded.get(name))) continue;
      String content = latest.map(skill -> "标注规范 " + name + " 已更新；此版本取代历史口径。\n版本："
          + version + "\n说明：" + skill.summary().description() + "\n适用：" + skill.summary().whenToUse()
          + "\n正文：\n" + skill.body().substring(0, Math.min(8000, skill.body().length())))
          .orElse("标注规范 " + name + " 已删除，不得继续将历史正文作为有效规范。需要时请询问标注员。");
      log.append(new SessionEventData.DeveloperMessage(new Message.Developer("skill-live:" + name + ":" + version,
          List.of(new TextBlock(content)), new MessageSource.SystemPrompt())));
      loaded.put(name, version); changed = true;
    }
    scanned = log.size();
    return changed;
  }
}
