package com.labelhub.agent.zfr.infrastructure.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import com.labelhub.agent.zfr.runtime.tool.output.IToolOutputStore;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;
import java.util.UUID;

/**
 * 工具正文的文件存储。
 *
 * 目录按会话 ID 的摘要分桶，而不是直接把会话键拼进路径：会话键包含冒号等
 * 平台不允许的字符，也不应该成为可遍历的路径。读取时再比对元数据里的
 * 原始会话 ID，即使摘要碰撞也不会跨会话返回内容。
 *
 * 全文与元数据都先写临时文件再原子替换：进程中断不会留下半截正文，
 * 已保存的结果也不会被覆盖（outputId 每次新建）。
 */
public final class FileToolOutputStore implements IToolOutputStore {

  private static final System.Logger LOG =
      System.getLogger(FileToolOutputStore.class.getName());

  private static final String UUID_PATTERN =
      "[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}";

  /** 单次读取上限：超过这个大小的结果已经不属于本场景，宁可报错也不把堆打满。 */
  private static final long MAX_READ_BYTES = 32L * 1024 * 1024;

  private final Path root;

  private final ObjectMapper objectMapper;

  public FileToolOutputStore(AgentZfrProperties properties, ObjectMapper objectMapper) {
    this(Path.of(properties.getZfr().getToolOutput().getDir()), objectMapper);
  }

  public FileToolOutputStore(Path root, ObjectMapper objectMapper) {
    this.root = Objects.requireNonNull(root, "root");
    this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper");
  }

  @Override
  public Reference saveText(String sessionId, String toolName, String callId, String text) {
    requireText(sessionId, "sessionId");
    Objects.requireNonNull(text, "text");

    String outputId = UUID.randomUUID().toString();
    long characters = text.codePointCount(0, text.length());
    long bytes = text.getBytes(StandardCharsets.UTF_8).length;

    try {
      Path directory = root.resolve(bucket(sessionId));
      Files.createDirectories(directory);

      Path target = directory.resolve(outputId + ".txt");
      writeAtomically(target, text);

      Meta meta = new Meta(outputId, sessionId, toolName, callId, characters, bytes);
      writeAtomically(
          directory.resolve(outputId + ".json"),
          objectMapper.writeValueAsString(meta));

      return new Reference(outputId, bytes, characters);
    } catch (IOException failure) {
      // 存储失败不能把成功结果变成失败：由调用方保留原正文。
      throw new UncheckedIOException("Failed to save tool output", failure);
    }
  }

  @Override
  public Page readText(String sessionId, String outputId, long offset, int limit) {
    requireText(sessionId, "sessionId");

    if (outputId == null || !outputId.matches(UUID_PATTERN)) {
      throw new IllegalArgumentException("outputId must be the identifier from the truncation notice");
    }
    if (offset < 0) {
      throw new IllegalArgumentException("offset must not be negative");
    }
    if (limit < 1) {
      throw new IllegalArgumentException("limit must be positive");
    }

    try {
      Path directory = root.resolve(bucket(sessionId));
      Path metaFile = directory.resolve(outputId + ".json");
      Path textFile = directory.resolve(outputId + ".txt");

      if (!Files.isRegularFile(metaFile) || !Files.isRegularFile(textFile)) {
        throw new IllegalStateException("tool output is not available in this session");
      }

      Meta meta = objectMapper.readValue(metaFile.toFile(), Meta.class);

      // 会话归属校验：摘要只是目录名，真正的隔离条件是这一行。
      if (!sessionId.equals(meta.sessionId())) {
        throw new IllegalStateException("tool output belongs to another session");
      }
      if (meta.bytes() > MAX_READ_BYTES) {
        throw new IllegalStateException("tool output is too large to page in memory");
      }

      String text = Files.readString(textFile, StandardCharsets.UTF_8);
      int total = text.codePointCount(0, text.length());

      if (offset > total) {
        throw new IllegalStateException("offset exceeds the saved content");
      }

      int start = text.offsetByCodePoints(0, (int) offset);
      int available = total - (int) offset;
      int take = Math.min(limit, available);
      int end = text.offsetByCodePoints(start, take);

      long nextOffset = offset + take;
      return new Page(
          meta.outputId(),
          offset,
          nextOffset,
          total,
          nextOffset < total,
          text.substring(start, end));
    } catch (IOException failure) {
      throw new UncheckedIOException("Failed to read tool output", failure);
    }
  }

  /** 按会话 ID 摘要分桶：路径安全，且与原始会话键一一对应。 */
  private static String bucket(String sessionId) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hash = digest.digest(sessionId.getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash, 0, 16);
    } catch (NoSuchAlgorithmException failure) {
      throw new IllegalStateException("SHA-256 is not available", failure);
    }
  }

  private static void writeAtomically(Path target, String content) throws IOException {
    Path temp = Files.createTempFile(target.getParent(), target.getFileName().toString(), ".tmp");

    try {
      Files.writeString(temp, content, StandardCharsets.UTF_8);

      try {
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException unsupported) {
        Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
      }
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  private static void requireText(String value, String name) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(name + " must not be blank");
    }
  }

  /** 生成告警时只带 outputId 与原因，不回显正文或路径。 */
  public static void warnSaveFailure(String toolName, String callId, RuntimeException failure) {
    LOG.log(System.Logger.Level.WARNING,
        "tool output not saved; keeping the original result (tool=" + toolName
            + ", call=" + callId + "): " + failure.getMessage());
  }

  private record Meta(
      String outputId,
      String sessionId,
      String toolName,
      String callId,
      long characters,
      long bytes
  ) {
  }
}
