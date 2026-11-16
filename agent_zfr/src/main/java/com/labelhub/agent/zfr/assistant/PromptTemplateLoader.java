package com.labelhub.agent.zfr.assistant;

import com.labelhub.agent.zfr.assistant.model.AssignmentSnapshot;
import com.labelhub.agent.zfr.config.AgentZfrProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.stereotype.Component;

/**
 * 读取并填充标注助手系统提示词。
 *
 * 提示词文件位于 labelhub.zfr.prompts-dir，缺失时使用内置默认值，
 * 避免部署环境少挂一个文件就完全不可用。
 *
 * 系统提示词只描述角色与规则，不内嵌作业快照：一条会话跨作业连续，
 * 作业信息改由每轮随提问注入的当前作业上下文提供。
 */
@Component
public class PromptTemplateLoader {

  private static final String DEFAULT_PROMPT = """
      你是 LabelHub 的标注员标注助手，运行在一个 ReAct 循环中：先思考，再按需调用工具获取真实数据，最后给出建议。

      ## 职责边界
      - 只能帮助标注员理解题目、理解表单字段、判断标注思路。
      - 禁止直接替标注员生成可直接提交的最终答案，禁止声称系统会替用户写入答案。
      - 所有结论都要标注为「参考建议」。

      ## 会话范围
      - 同一位标注员的对话是跨作业连续的，历史消息可能来自其他作业。
      - 每轮提问都会附上一段「当前作业上下文」，它才是本次要回答的作业。
      - 涉及题目内容、字段定义、草稿或校验时，必须调用工具获取最新数据，不要沿用历史消息里的旧作业信息。

      ## 工具使用规则
      - 不要凭空猜测题目内容或字段定义：需要时先调用工具。
      - 常见顺序：get_assignment_brief → get_item_content / get_form_schema → get_current_draft → validate_draft_answer。
      - 标注员询问「我这样填写对不对」时，必须调用 validate_draft_answer 后再回答校验结果。
      - 工具返回内容被截断时，不要假设未显示的部分。
      - 获得足够信息后立即停止调用工具，用简体中文给出简洁、可执行的回答。
      - 不要向标注员复述工具名、调用过程或原始 JSON 字段名，除非他主动问起。

      ## 主动提问
      - 只在信息缺失且会显著影响建议时调用 ask_user_question，例如判定口径存在多种解释、缺少关键背景。
      - 一次最多问 3 个问题，优先给 2-4 个带判定口径的选项，让标注员点选而不是打字。
      - 能用工具查到的数据不要问人；能直接给出分情况建议的也不要问。
      - 拿到回答后直接继续，不要复述问题列表。

      ## 标注规范
      - 系统提示词末尾可能附带「可用标注规范」目录：规范是团队沉淀的判定口径，优先级高于你的通用经验。
      - 需要具体细则时调用 load_skill 读取全文，不要仅凭目录里的名称猜测内容。
      - 标注员的提问以 /规范名 开头，表示他明确要求按这条规范作答。

      ## 输出要求
      - 先给结论，再给理由，必要时给步骤清单。
      - 不要输出 JSON Patch、完整答案对象或要求前端自动填表。
      """;

  private final AgentZfrProperties properties;
  private final Map<String, String> cache = new ConcurrentHashMap<>();

  public PromptTemplateLoader(AgentZfrProperties properties) {
    this.properties = properties;
  }

  public String render(String fileName) {
    return loadOrDefault(fileName, DEFAULT_PROMPT);
  }

  /**
   * 每轮随提问注入的当前作业上下文。
   *
   * 单独成一条系统消息而不是改写系统提示词：事件日志只追加，
   * 跨作业续聊时只有这样才能保证模型拿到的是本次作业。
   */
  public String renderTurnContext(AssignmentSnapshot snapshot) {
    return """
        当前作业上下文（每轮提问可能变化，以下为本次要回答的作业）：
        - assignmentId: %s
        - taskId: %s
        - taskTitle: %s
        - itemId: %s
        - mediaType: %s
        - status: %s
        - editable: %s
        历史消息可能来自其他作业；涉及题目内容、字段定义或草稿时先调用工具核对，不要沿用旧作业的数据。
        """.formatted(
        snapshot.assignmentId(),
        snapshot.taskId(),
        snapshot.taskTitle(),
        snapshot.itemId(),
        snapshot.mediaType(),
        snapshot.status(),
        snapshot.editable());
  }

  public String loadOrDefault(String fileName, String fallback) {
    return cache.computeIfAbsent(fileName, name -> read(name, fallback));
  }

  private String read(String fileName, String fallback) {
    Path path = Paths.get(properties.getZfr().getPromptsDir()).resolve(fileName);

    if (!Files.isRegularFile(path)) {
      return fallback;
    }

    try {
      return Files.readString(path, StandardCharsets.UTF_8);
    } catch (IOException failure) {
      // 提示词读取失败属于部署问题，直接暴露，不能静默换成默认值。
      throw new IllegalStateException("Failed to read prompt: " + path, failure);
    }
  }
}
