package com.labelhub.agent.zfr.assistant.skill;

import com.labelhub.agent.zfr.config.AgentZfrProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * 标注规范（Skill）目录。
 *
 * 规范文件放在 labelhub.zfr.skills-dir 下：
 *   - <root>/<name>/SKILL.md：团队规范，由运营维护，助手侧只读；
 *   - <root>/user/<labelerId>/<name>/SKILL.md：标注员自己的规范，
 *     由对话创建或规范库删除，互相之间完全隔离。
 * 头部用 YAML 片段声明 name / description / whenToUse，正文是具体判定口径。
 * 系统提示词每轮只注入「目录」，正文由 load_skill 工具按需加载，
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

  /** 标注员标识来自 backend 的数值 ID，这里仍限制字符集，防止路径穿越。 */
  private static final Pattern VALID_OWNER = Pattern.compile("[A-Za-z0-9_-]{1,32}");

  private static final String SKILL_FILE = "SKILL.md";
  private static final String USER_DIR = "user";

  /** 删除用回收区，不参与目录扫描；保留原文便于人工恢复。 */
  private static final String TRASH_DIR = ".trash";

  /** 与 load_skill 的截断上限保持一致：保存更长的正文只会得到半截内容。 */
  public static final int MAX_BODY_LENGTH = 8000;
  public static final int MAX_DESCRIPTION_LENGTH = 200;
  public static final int MAX_WHEN_TO_USE_LENGTH = 200;

  /** 团队规范与个人规范的来源标记，前端据此分组。 */
  public static final String SOURCE_BUILTIN = "builtin";
  public static final String SOURCE_PERSONAL = "mine";

  private final AgentZfrProperties properties;

  public AssistantSkillCatalog(AgentZfrProperties properties) {
    this.properties = properties;
  }

  /**
   * 当前可用的规范目录：团队规范 + 该标注员的个人规范。
   *
   * ownerId 为空时只返回团队规范，供没有标注员上下文的调用方使用。
   */
  public List<SkillSummary> list(String ownerId) {
    List<SkillSummary> skills = new ArrayList<>(scan(skillsRoot(), SOURCE_BUILTIN));
    Path owned = ownerDirectory(ownerId, false);

    if (owned != null) {
      skills.addAll(scan(owned, SOURCE_PERSONAL));
    }

    skills.sort(Comparator.comparing(SkillSummary::name));
    return List.copyOf(skills);
  }

  public List<SkillSummary> list() {
    return list(null);
  }

  /** 读取一份规范的正文；名称非法或文件缺失时返回空。个人规范优先。 */
  public Optional<LoadedSkill> load(String name, String ownerId) {
    String normalized = normalizeName(name);

    if (normalized == null) {
      return Optional.empty();
    }

    Path owned = ownerDirectory(ownerId, false);

    if (owned != null) {
      Optional<LoadedSkill> personal = read(
          normalized, owned.resolve(normalized).resolve(SKILL_FILE), SOURCE_PERSONAL);

      if (personal.isPresent()) {
        return personal;
      }
    }

    return read(
        normalized, skillsRoot().resolve(normalized).resolve(SKILL_FILE), SOURCE_BUILTIN);
  }

  /** 资料仅支持 references 下的单层 Markdown，元数据不进入全部正文上下文。 */
  public List<ResourceSummary> resources(String name, String owner, String fieldName, String label) {
    Path dir = packageDirectory(name, owner).resolve("references");
    safePath(dir);
    if (!Files.isDirectory(dir)) return List.of();
    try (var files = Files.list(dir)) {
      List<ResourceSummary> result = new ArrayList<>();
      for (Path file : files.sorted().limit(50).toList()) {
        if (!file.getFileName().toString().matches("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}\\.md")) continue;
        SkillResource resource = readResourceFile(file);
        if (matches(resource.summary(), fieldName, label)) result.add(resource.summary());
        if (result.size() == 8) break;
      }
      return List.copyOf(result);
    } catch (IOException failure) { throw AssistantSkillException.failed("读取规范资料索引失败", failure); }
  }

  public SkillResource resource(String name, String owner, String path, String fieldName, String label) {
    if (path == null || !path.matches("references/[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}\\.md"))
      throw AssistantSkillException.invalid("资料路径只能是 references/文件名.md");
    SkillResource resource = readResourceFile(packageDirectory(name, owner).resolve(path));
    if (!matches(resource.summary(), fieldName, label))
      throw AssistantSkillException.invalid("该资料不适用于当前字段");
    return resource;
  }

  private Path packageDirectory(String name, String owner) {
    LoadedSkill skill = load(name, owner).orElseThrow(() -> AssistantSkillException.invalid("规范不存在"));
    String normalized = requireName(name);
    return SOURCE_PERSONAL.equals(skill.summary().source())
        ? ownerDirectory(owner, false).resolve(normalized) : skillsRoot().resolve(normalized);
  }

  private SkillResource readResourceFile(Path file) {
    safePath(file);
    try {
      if (!Files.isRegularFile(file) || Files.size(file) > 16384)
        throw AssistantSkillException.invalid("规范资料缺失或超过 16KB");
      // 有界读取，避免检查与读取之间文件增长造成无界占用。
      byte[] bytes;
      try (var input = Files.newInputStream(file)) { bytes = input.readNBytes(16385); }
      if (bytes.length > 16384) throw AssistantSkillException.invalid("规范资料超过 16KB");
      String raw = new String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n");
      if (!raw.startsWith("---\n") || raw.indexOf("\n---", 4) < 0)
        throw AssistantSkillException.invalid("规范资料必须声明 description 和 fields");
      int end = raw.indexOf("\n---", 4);
      String description = "";
      List<String> fields = List.of();
      for (String line : raw.substring(4, end).split("\n")) {
        int colon = line.indexOf(':');
        if (colon < 0) continue;
        String key = line.substring(0, colon).trim();
        String value = stripQuotes(line.substring(colon + 1).trim());
        if ("description".equals(key)) description = value;
        if ("fields".equals(key)) fields = java.util.Arrays.stream(value.split(",")).map(String::trim)
            .filter(v -> !v.isBlank()).toList();
      }
      String body = raw.substring(end + 4).strip();
      if (fields.isEmpty() || fields.size() > 32 || fields.stream().anyMatch(f -> f.length() > 160)
          || description.isBlank() || description.length() > 200 || body.isBlank() || body.length() > 4000)
        throw AssistantSkillException.invalid("资料需声明字段、简介，正文需为 1-4000 字符");
      return new SkillResource(new ResourceSummary("references/" + file.getFileName(),
          description, fields, sha256(bytes)), body);
    } catch (IOException failure) { throw AssistantSkillException.failed("读取规范资料失败", failure); }
  }

  private static boolean matches(ResourceSummary resource, String fieldName, String label) {
    return resource.fields().contains("*") || resource.fields().contains(fieldName)
        || (label != null && !label.isBlank() && resource.fields().contains(label));
  }

  public record ResourceSummary(String path, String description, List<String> fields, String version) {}
  public record SkillResource(ResourceSummary summary, String content) {}

  public Optional<LoadedSkill> load(String name) {
    return load(name, null);
  }

  /** 名称是否已被团队规范占用：个人规范不能覆盖团队口径。 */
  public boolean ownsBuiltinName(String name) {
    String normalized = normalizeName(name);
    return normalized != null
        && Files.isRegularFile(skillsRoot().resolve(normalized).resolve(SKILL_FILE));
  }

  /** 该标注员是否已有同名个人规范（决定卡片提示「新建」还是「更新」）。 */
  public boolean ownsPersonal(String name, String ownerId) {
    String normalized = normalizeName(name);
    Path owned = ownerDirectory(ownerId, false);
    return normalized != null
        && owned != null
        && Files.isRegularFile(owned.resolve(normalized).resolve(SKILL_FILE));
  }

  /**
   * 基于读取时的版本保存个人规范；比较与替换在同一文件锁内完成。
   *
   * 正文超过 load_skill 的上限时直接拒绝，而不是悄悄截断：
   * 截断后的规范会让模型按半份口径作答，比保存失败更危险。
   */
  public SkillSummary save(
      String ownerId,
      String name,
      String description,
      String whenToUse,
      String content,
      String baseVersion
  ) {
    String owner = requireOwner(ownerId);
    String normalized = requireName(name);

    if (ownsBuiltinName(normalized)) {
      throw AssistantSkillException.conflict(
          "规范名 " + normalized + " 已被团队规范占用，请换一个名称");
    }

    String normalizedDescription = normalizeLine(description);

    if (normalizedDescription.isEmpty()) {
      throw AssistantSkillException.invalid("description 不能为空");
    }
    if (normalizedDescription.length() > MAX_DESCRIPTION_LENGTH) {
      throw AssistantSkillException.invalid(
          "description 最多 " + MAX_DESCRIPTION_LENGTH + " 个字符");
    }

    String normalizedWhenToUse = normalizeLine(whenToUse);

    if (normalizedWhenToUse.length() > MAX_WHEN_TO_USE_LENGTH) {
      throw AssistantSkillException.invalid(
          "whenToUse 最多 " + MAX_WHEN_TO_USE_LENGTH + " 个字符");
    }

    String body = normalizeBody(content);

    if (body.isEmpty()) {
      throw AssistantSkillException.invalid("content 不能为空");
    }
    if (body.length() > MAX_BODY_LENGTH) {
      throw AssistantSkillException.invalid(
          "content 最多 " + MAX_BODY_LENGTH + " 个字符，请精简规范正文");
    }

    return locked(owner, normalized, () -> {
      if (ownsBuiltinName(normalized)) throw AssistantSkillException.conflict("团队规范不可覆盖");
      Path dir = ownerDirectory(owner, true).resolve(normalized);
      Path file = dir.resolve(SKILL_FILE);
      try {
        safePath(file);
        String actual = Files.exists(file) ? sha256(Files.readAllBytes(file)) : "missing";
        if (baseVersion == null || !actual.equals(baseVersion))
          throw AssistantSkillException.conflict("规范已变更或缺少基础版本，请重新加载并生成草稿后再保存");
        safePath(dir);
        Files.createDirectories(dir);
        writeAtomically(file, render(normalized, normalizedDescription, normalizedWhenToUse, body));
      } catch (IOException failure) {
        throw AssistantSkillException.failed("保存规范失败", failure);
      }
      return new SkillSummary(normalized, normalizedDescription, normalizedWhenToUse, SOURCE_PERSONAL);
    });
  }

  @Deprecated
  public SkillSummary save(String owner, String name, String description, String whenToUse, String content) {
    return save(owner, name, description, whenToUse, content, null);
  }

  /**
   * 删除一条个人规范。
   *
   * 不递归删除文件：把整个目录原子移动到 .trash，误删后还能人工恢复；
   * 团队规范不允许通过这里删除。
   */
  public SkillSummary delete(String ownerId, String name) {
    String owner = requireOwner(ownerId);
    String normalized = requireName(name);
    return locked(owner, normalized, () -> {
      Path dir = ownerDirectory(owner, false).resolve(normalized);
      safePath(dir.resolve(SKILL_FILE));

      if (!Files.isRegularFile(dir.resolve(SKILL_FILE))) {
        throw AssistantSkillException.invalid("我的规范库里没有 " + normalized);
      }

      SkillSummary summary = load(normalized, owner)
          .map(LoadedSkill::summary)
          .orElse(new SkillSummary(normalized, "", "", SOURCE_PERSONAL));

      try {
        Path trash = skillsRoot().resolve(TRASH_DIR);
        safePath(trash);
        Files.createDirectories(trash);
        move(dir, trash.resolve(
            owner + "-" + normalized + "-" + UUID.randomUUID()));
      } catch (IOException failure) {
        throw AssistantSkillException.failed("删除规范失败", failure);
      }

      return summary;
    });
  }

  /**
   * 渲染系统提示词里的规范目录。
   *
   * 没有规范时返回空串，调用方据此跳过注入，避免在没有配置规范的部署里
   * 多出一段空壳说明。
   */
  public String renderIndex(String ownerId) {
    List<SkillSummary> skills = list(ownerId);

    if (skills.isEmpty()) {
      return "";
    }

    StringBuilder builder = new StringBuilder();
    builder.append("## 可用标注规范（Skills）\n");
    builder.append("- 以下规范是团队沉淀或标注员自己保存的判定口径，涉及相关判断时优先遵循，不要凭个人经验臆造。\n");

    for (SkillSummary skill : skills) {
      builder.append("- ").append(skill.name()).append("：").append(skill.description());

      if (skill.whenToUse() != null && !skill.whenToUse().isBlank()) {
        builder.append("（适用：").append(skill.whenToUse()).append("）");
      }
      if (SOURCE_PERSONAL.equals(skill.source())) {
        builder.append("（我的规范）");
      }

      builder.append('\n');
    }

    builder.append("- 需要使用某条规范的具体细则时，调用 load_skill(name) 读取全文；");
    builder.append("标注员的问题以 /规范名 开头，表示他已明确要求按该规范作答。\n");

    return builder.toString();
  }

  public String renderIndex() {
    return renderIndex(null);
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
    return Paths.get(dir).toAbsolutePath().normalize();
  }

  /**
   * 个人规范目录。
   *
   * ownerId 非法时读路径返回 null（退化为只看团队规范），写路径直接报错，
   * 避免把文件写到预期之外的位置。
   */
  private Path ownerDirectory(String ownerId, boolean create) {
    if (ownerId == null || ownerId.isBlank()) {
      return null;
    }

    String owner = ownerId.trim();

    if (!VALID_OWNER.matcher(owner).matches()) {
      if (create) {
        throw AssistantSkillException.invalid("标注员标识不合法");
      }
      return null;
    }

    Path dir = skillsRoot().resolve(USER_DIR).resolve(owner);

    if (create) {
      try {
        safePath(dir);
        Files.createDirectories(dir);
      } catch (IOException failure) {
        throw AssistantSkillException.failed("创建规范目录失败", failure);
      }
    }

    return dir;
  }

  private String requireOwner(String ownerId) {
    if (ownerId == null || ownerId.isBlank()) {
      throw AssistantSkillException.invalid("缺少标注员标识");
    }

    String owner = ownerId.trim();

    if (!VALID_OWNER.matcher(owner).matches()) {
      throw AssistantSkillException.invalid("标注员标识不合法");
    }

    return owner;
  }

  private String requireName(String name) {
    String normalized = normalizeName(name);

    if (normalized == null) {
      throw AssistantSkillException.invalid(
          "规范名只能包含小写字母、数字和短横线，且以字母或数字开头");
    }

    return normalized;
  }

  private List<SkillSummary> scan(Path root, String source) {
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

        read(dir.getFileName().toString(), file, source)
            .ifPresent(skill -> skills.add(skill.summary()));
      }
    } catch (IOException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "failed to scan skills directory " + root + ": " + failure.getMessage());
      return List.of();
    }

    return skills;
  }

  private Optional<LoadedSkill> read(String directoryName, Path file, String source) {
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }

    try {
      safePath(file);
      byte[] bytes = Files.readAllBytes(file);
      Parsed parsed = parse(directoryName, new String(bytes, StandardCharsets.UTF_8), source);
      return Optional.of(new LoadedSkill(parsed.summary(), parsed.body(), sha256(bytes)));
    } catch (IOException failure) {
      LOG.log(System.Logger.Level.WARNING,
          "failed to read skill " + file + ": " + failure.getMessage());
      return Optional.empty();
    }
  }

  /**
   * 拆分 YAML 头部与正文。
   *
   * 只解析 "key: value" 这种最简形式：规范文件由人维护，
   * 引入 YAML 解析库会把部署依赖变重，收益很小。
   */
  private Parsed parse(String directoryName, String raw, String source) {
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

    SkillSummary summary = new SkillSummary(
        normalizedName, summaryDescription, whenToUse, source);
    return new Parsed(summary, body);
  }

  private String render(String name, String description, String whenToUse, String body) {
    StringBuilder builder = new StringBuilder();
    builder.append("---\n");
    builder.append("name: ").append(name).append('\n');
    builder.append("description: ").append(description).append('\n');

    if (!whenToUse.isEmpty()) {
      builder.append("whenToUse: ").append(whenToUse).append('\n');
    }

    builder.append("---\n\n");
    builder.append(body).append('\n');
    return builder.toString();
  }

  /**
   * 规范化正文：统一换行、去掉模型可能自带的前言，避免重复 YAML 头。
   */
  private String normalizeBody(String content) {
    if (content == null) {
      return "";
    }

    String text = content.replace("\r\n", "\n").replace('\r', '\n').strip();

    if (text.startsWith("\uFEFF")) {
      text = text.substring(1).strip();
    }

    if (text.startsWith("---\n")) {
      int end = text.indexOf("\n---", 4);

      if (end > 0) {
        String header = text.substring(4, end).toLowerCase(Locale.ROOT);

        // 只剥离 name/description/whenToUse 这类元信息头；
        // 正文里的 Markdown 分割线不应被误删。
        if (header.contains("name:") || header.contains("description:")) {
          text = text.substring(end + 4).strip();
        }
      }
    }

    return text;
  }

  /** 单行元信息：折叠换行与连续空白，避免把 YAML 结构写坏。 */
  private static String normalizeLine(String value) {
    if (value == null) {
      return "";
    }

    String text = stripQuotes(value.replace("\r\n", " ").replace('\r', ' ').replace('\n', ' ').trim());

    if (text.isEmpty()) {
      return "";
    }

    return text.replaceAll("\\s{2,}", " ");
  }

  private static void writeAtomically(Path file, String content) throws IOException {
    Path dir = file.getParent();
    Path temp = dir.resolve(SKILL_FILE + ".tmp-" + UUID.randomUUID());
    // 不退化成普通覆盖：不支持原子替换时让调用方明确看到失败。

    try {
      Files.writeString(
          temp,
          content,
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING);
      Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  private static void move(Path source, Path target) throws IOException {
    try {
      Files.move(source, target, StandardCopyOption.ATOMIC_MOVE);
    } catch (AtomicMoveNotSupportedException | FileAlreadyExistsException unsupported) {
      // 原子替换语义由文件系统决定：不支持或目标已存在时退回普通覆盖。
      Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  private <T> T locked(String owner, String name, java.util.function.Supplier<T> action) {
    Path lockDir = skillsRoot().resolve(".locks");
    Path lockFile = lockDir.resolve(owner + "--" + name + ".lock");
    try {
      safePath(lockFile);
      Files.createDirectories(lockDir);
      try (var channel = java.nio.channels.FileChannel.open(lockFile,
          StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
        while (true) {
          java.nio.channels.FileLock lock = null;
          try { lock = channel.tryLock(); }
          catch (java.nio.channels.OverlappingFileLockException busy) { /* 另一个 Catalog 实例持锁。 */ }
          if (lock != null) {
            try { return action.get(); } finally { lock.release(); }
          }
          if (System.nanoTime() >= deadline) throw AssistantSkillException.conflict("规范正在被修改，请稍后重试");
          try { Thread.sleep(25); }
          catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw AssistantSkillException.conflict("规范保存已中断");
          }
        }
      }
    } catch (IOException failure) { throw AssistantSkillException.failed("规范文件锁失败", failure); }
  }

  /** 拒绝通过软链接或目录联接访问其他用户目录。部署根目录是唯一受信任锚点。 */
  private void safePath(Path path) {
    Path root = skillsRoot();
    Path absolute = path.toAbsolutePath().normalize();
    if (!absolute.startsWith(root)) throw AssistantSkillException.invalid("规范路径越界");
    Path current = root;
    for (Path part : root.relativize(absolute)) {
      current = current.resolve(part);
      if (Files.exists(current, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        try {
          if (Files.isSymbolicLink(current) || !current.toRealPath().equals(root.toRealPath().resolve(root.relativize(current))))
            throw AssistantSkillException.invalid("规范路径不允许链接或目录联接");
        } catch (IOException failure) { throw AssistantSkillException.failed("规范路径校验失败", failure); }
      }
    }
  }

  private static String sha256(byte[] bytes) {
    try { return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)); }
    catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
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

  /** 目录里的一条规范摘要。source 为 builtin 或 mine。 */
  public record SkillSummary(
      String name,
      String description,
      String whenToUse,
      String source
  ) {}

  /** 规范全文。 */
  public record LoadedSkill(SkillSummary summary, String body, String version) {}

  private record Parsed(SkillSummary summary, String body) {}
}