package com.labelhub.agent.zfr.runtime.tool.output;

/**
 * 超长工具正文的保存与按需读取。
 *
 * 会话身份由运行层注入，模型只能看到 outputId：读取不接受文件路径，
 * 也不能指定其他会话，避免把「读片段」变成任意文件读取。
 */
public interface IToolOutputStore {

  /** 保存全文；返回的引用会写进给模型的省略提示。 */
  Reference saveText(String sessionId, String toolName, String callId, String text);

  /**
   * 按 Unicode 码点分页读取。
   *
   * @param sessionId 必须是保存时的会话
   * @param outputId  缩略提示里的真实 ID
   * @param offset    起始码点，非负
   * @param limit     单页码点数，由调用方按预算限制
   */
  Page readText(String sessionId, String outputId, long offset, int limit);

  /** 一次保存的索引信息。 */
  record Reference(String outputId, long bytes, long characters) {
  }

  /** 一页正文；nextOffset 可直接用于下一页。 */
  record Page(
      String outputId,
      long offset,
      long nextOffset,
      long totalCharacters,
      boolean hasMore,
      String text
  ) {
  }
}
