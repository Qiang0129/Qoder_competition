package com.labelhub.agent.zfr.assistant.interaction;

import java.util.List;
import java.util.Objects;

/**
 * 模型在一次主动提问中提出的单个问题。
 *
 * @param id            问题标识，前端回传答案时按它对齐
 * @param header        短标题，卡片上做标签展示
 * @param question      问题正文
 * @param multiSelect   是否允许多选
 * @param options       候选项；为空时只能自由输入
 * @param allowFreeText 除候选项外是否允许自由输入
 */
public record AssistantQuestion(
    String id,
    String header,
    String question,
    boolean multiSelect,
    List<Option> options,
    boolean allowFreeText
) {

  public AssistantQuestion {
    Objects.requireNonNull(id, "id");
    Objects.requireNonNull(question, "question");
    options = options == null ? List.of() : List.copyOf(options);
  }

  /** 一个候选项；description 用于补充判定口径。 */
  public record Option(String label, String description) {

    public Option {
      Objects.requireNonNull(label, "label");
    }
  }
}