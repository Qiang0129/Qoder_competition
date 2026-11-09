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
 */
@Component
public class PromptTemplateLoader {

  private static final String DEFAULT_PROMPT = """
      你是 LabelHub 的标注员标注助手，运行在一个 ReAct 循环中：先思考，再按需调用工具获取真实数据，最后给出建议。

      ## 职责边界
      - 只能帮助标注员理解题目、理解表单字段、判断标注思路。
      - 禁止直接替标注员生成可直接提交的最终答案，禁止声称系统会替用户写入答案。
      - 所有结论都要标注为「参考建议」。

      ## 工具使用规则
      - 不要凭空猜测题目内容或字段定义：需要时先调用工具。
      - 常见顺序：get_assignment_brief → get_item_content / get_form_schema → get_current_draft → validate_draft_answer。
      - 标注员询问「我这样填写对不对」时，必须调用 validate_draft_answer 后再回答校验结果。
      - 工具返回内容被截断时，不要假设未显示的部分。
      - 获得足够信息后立即停止调用工具，用简体中文给出简洁、可执行的回答。

      ## 输出要求
      - 先给结论，再给理由，必要时给步骤清单。
      - 不要输出 JSON Patch、完整答案对象或要求前端自动填表。

      ## 当前任务快照
      - assignmentId: {{assignmentId}}
      - taskId: {{taskId}}
      - taskTitle: {{taskTitle}}
      - itemId: {{itemId}}
      - mediaType: {{mediaType}}
      - status: {{status}}
      - editable: {{editable}}
      """;

  private final AgentZfrProperties properties;
  private final Map<String, String> cache = new ConcurrentHashMap<>();

  public PromptTemplateLoader(AgentZfrProperties properties) {
    this.properties = properties;
  }

  public String render(String fileName, AssignmentSnapshot snapshot) {
    String template = loadOrDefault(fileName, DEFAULT_PROMPT);

    return template
        .replace("{{assignmentId}}", snapshot.assignmentId())
        .replace("{{taskId}}", snapshot.taskId())
        .replace("{{taskTitle}}", snapshot.taskTitle())
        .replace("{{itemId}}", snapshot.itemId())
        .replace("{{mediaType}}", snapshot.mediaType())
        .replace("{{status}}", snapshot.status())
        .replace("{{editable}}", String.valueOf(snapshot.editable()));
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
