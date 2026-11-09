package com.labelhub.agent.zfr.runtime.tool;

/**
 * 一次工具注册对应的撤销句柄。
 */
@FunctionalInterface
public interface ToolRegistration extends AutoCloseable {

  /** 撤销本次注册；重复调用应当无效。 */
  @Override
  void close();
}
