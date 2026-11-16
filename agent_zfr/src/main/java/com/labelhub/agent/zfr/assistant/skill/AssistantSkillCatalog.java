package com.labelhub.agent.zfr.assistant.skill;

import com.labelhub.agent.zfr.config.AgentZfrProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 标注规范（Skill）目录。
 *
 * 规范文件放在 labelhub.zfr.skills-dir 下的 <name>/SKILL.md，
 * 头部用 YAML 片段声明 name / description / whenToUse，正文是具体判定口径。
 * 系统提示词只注入「目录」，正文由 load_skill 工具按需加载，
 * 避免把全部规范一次性塞进上下文。
 *
 * 目录规模是个位数量级，因此每次调用都重新扫描而不做缓存：
 * 规范是要频繁改的运营内容，重启才生效的缓存比多读几个文件更糟。
 */
@Component
public class AssistantSkillCatalog {

  private static final System.Logger LOG =
      System.getLogger(AssistantSkillCatalog.class.getName());

  /** 规范名会出现在提示词与工具参数里，限制成保守字符集。 */
  private static final Pattern VALID_NAME = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");

  private static final String SKILL_FILE = "SKILL.md";

  private final AgentZfrProperties properties;

  public AssistantSkillCatalog(AgentZfrProperties properties) {
    this.properties = properties;
  }

  /** 当前可用的规范目录，按名称排序保证提示词稳定。 */
  public List<SkillSummary> list() {
    Path root = skillsRoot();

    if (!Files.isDirectory(root)) {
      return List.of();
    }

    List<SkillSummary> skills = new ArrayList<>();

    try (var entries = Files.list(root)) {
      for (Path dir : entries.filter(Files::isDirectory).toList()) {
        Path file = dir.resolve(SKILL_FILE);

        if (!Files.isRegularFile(file)) {
          continue;
        }

        String directoryName = dir.getFileName().toString();
        SkillSummary summary = readSummary(directoryName, file);

        if (summary != null) {
          skills.add(summary);
        }
      }
    } catch (IOException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "failed to scan skills directory " + root + ": " + failure.getMessage());
      return List.of();
    }

    skills.sort(Comparator.comparing(SkillSummary::name));
    return List.copyOf(skills);
  }

  /** 读取一份规范的正文；名称非法或文件缺失时返回空。 */
  public Optional<LoadedSkill> load(String name) {
    String normalized = normalizeName(name);

    if (normalized == null) {
      return Optional.empty();
    }

    Path file = skillsRoot().resolve(normalized).resolve(SKILL_FILE);

    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }

    try {
      Parsed parsed = parse(normalized, Files.readString(file, StandardCharsets.UTF_8));
      return Optional.of(new LoadedSkill(parsed.summary(), parsed.body()));
    } catch (IOException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "failed to read skill " + file + ": " + failure.getMessage());
      return Optional.empty();
    }
  }

  /**
   * 渲染系统提示词里的规范目录。
   *
   * 没有规范时返回空串，调用方据此保持原提示词不变，
   * 避免在没有配置规范的部署里多出一段空壳说明。
   */
  public String renderIndex() {
    List<SkillSummary> skills = list();

    if (skills.isEmpty()) {
      return "";
    }

    StringBuilder builder = new StringBuilder();
    builder.append("## 可用标注规范（Skills）\n");
    builder.append("- 以下规范是团队沉淀的判定口径，涉及相关判断时优先遵循，不要凭个人经验臆造。\n");

    for (SkillSummary skill : skills) {
      builder.append("- ").append(skill.name()).append("：").append(skill.description());

      if (skill.whenToUse() != null && !skill.whenToUse().isBlank()) {
        builder.append("（适用：").append(skill.whenToUse()).append("）");
      }

      builder.append('\n');
    }

    builder.append("- 需要使用某条规范的具体细则时，调用 load_skill(name) 读取全文；");
    builder.append("标注员的问题以 /规范名 开头，表示他已明确要求按该规范作答。\n");

    return builder.toString();
  }

  /** 规范名统一小写并去掉首尾空白，兼容前端手输。 */
  public static String normalizeName(String value) {
    if (value == null) {
      return null;
    }

    String name = value.trim().toLowerCase(Locale.ROOT);
    return VALID_NAME.matcher(name).matches() ? name : null;
  }

  private Path skillsRoot() {
    String configured = properties.getZfr().getSkillsDir();
    String dir = configured == null || configured.isBlank() ? "agent_zfr/skills" : configured;
    return Paths.get(dir);
  }

  private SkillSummary readSummary(String directoryName, Path file) {
    try {
      Parsed parsed = parse(directoryName, Files.readString(file, StandardCharsets.UTF_8));
      return parsed.summary();
    } catch (IOException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "failed to read skill " + file + ": " + failure.getMessage());
      return null;
    }
  }

  /**
   * 拆分 YAML 头部与正文。
   *
   * 只解析 "key: value" 这种最简形式：规范文件由人维护，
   * 引入 YAML 解析库会把部署依赖变重，收益很小。
   */
  private Parsed parse(String directoryName, String raw) {
    String text = raw.replace("\r\n", "\n").replace('\r', '\n');
    String name = directoryName;
    String description = "";
    String whenToUse = "";
    String body = text;

    if (text.startsWith("---\n")) {
      int end = text.indexOf("\n---", 4);

      if (end > 0) {
        for (String line : text.substring(4, end).split("\n")) {
          int colon = line.indexOf(':');

          if (colon <= 0) {
            continue;
          }

          String key = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
          String value = stripQuotes(line.substring(colon + 1).trim());

          switch (key) {
            case "name" -> name = value;
            case "description" -> description = value;
            case "whentouse" -> whenToUse = value;
            default -> {
              // 未知字段忽略：规范文件允许后续增加自定义元信息。
            }
          }
        }

        body = text.substring(end + 4).stripLeading();
      }
    }

    String normalizedName = normalizeName(name);

    if (normalizedName == null) {
      normalizedName = normalizeName(directoryName);
    }

    if (normalizedName == null) {
      normalizedName = directoryName;
    }

    String summaryDescription = description.isBlank()
        ? firstLine(body)
        : description;

    SkillSummary summary = new SkillSummary(normalizedName, summaryDescription, whenToUse);
    return new Parsed(summary, body);
  }

  private static String firstLine(String body) {
    for (String line : body.split("\n")) {
      String trimmed = line.trim();

      if (!trimmed.isEmpty() && !trimmed.startsWith("#")) {
        return trimmed;
      }
    }

    return "（未填写说明）";
  }

  private static String stripQuotes(String value) {
    if (value.length() >= 2) {
      char first = value.charAt(0);
      char last = value.charAt(value.length() - 1);

      if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
        return value.substring(1, value.length() - 1);
      }
    }

    return value;
  }

  /** 目录里的一条规范摘要。 */
  public record SkillSummary(String name, String description, String whenToUse) {}

  /** 规范全文。 */
  public record LoadedSkill(SkillSummary summary, String body) {}

  private record Parsed(SkillSummary summary, String body) {}
}