# 标注助手 Agent 文档索引

本目录只记录 Labeler Assistant / 对话 Agent（`agent_zfr/` 与对应后端代理）的开发和设计文档。

AI 预审 Agent（AI Reviewer）的路线图、设计与开发记录在 [docs/ai-review](../ai-review/README.md)，不要写入本目录。

## 常驻文档

- [开发记录.md](开发记录.md)：聊天助手相关提交记录。
- `design/_模板/`：需要写设计时的模板。

## 协作边界

- 本目录新增或修改文档时，只描述标注助手/对话 Agent。
- 涉及预审规则、预审评分、预审结果和反馈闭环的内容，写到 `docs/ai-review/`。
- 共享代码（如 backend 通用接口、前端公共组件）按实际影响面记录在对应模块文档或提交说明中。
