package com.labelhub.agent.zfr.assistant.skill;

/**
 * 规范库写入失败。
 *
 * 调用方（内部接口）按 kind 映射 HTTP 状态码：参数问题 400、名称冲突 409、
 * 磁盘问题 500。把「为什么失败」留在类型里，前端才能给出可操作提示，
 * 例如「团队规范占用名称，请换一个」而不是笼统的保存失败。
 */
public final class AssistantSkillException extends RuntimeException {

  public enum Kind {
    INVALID,
    CONFLICT,
    FAILED
  }

  private final Kind kind;

  private AssistantSkillException(Kind kind, String message, Throwable cause) {
    super(message, cause);
    this.kind = kind;
  }

  public static AssistantSkillException invalid(String message) {
    return new AssistantSkillException(Kind.INVALID, message, null);
  }

  public static AssistantSkillException conflict(String message) {
    return new AssistantSkillException(Kind.CONFLICT, message, null);
  }

  public static AssistantSkillException failed(String message, Throwable cause) {
    return new AssistantSkillException(Kind.FAILED, message + "：" + describe(cause), cause);
  }

  public Kind kind() {
    return kind;
  }

  private static String describe(Throwable cause) {
    if (cause == null) {
      return "unknown";
    }
    return cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
  }
}