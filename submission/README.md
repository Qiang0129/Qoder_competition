# LabelHub 数据标注平台提交说明

本文是 LabelHub 比赛提交包与网页文档中心的入口说明，面向评审、验收和交付人员，按仓库当前实现维护。实际交付基线以完整 Git 提交 SHA 和部署回执为准；本地开发启动见 [根 README](https://github.com/Qiang0129/Qoder_competition/blob/main/README.md)。

文中的资料链接指向 GitHub 仓库文件；在网页内直接预览或下载资料，请使用文档中心目录。

## 1. 项目简介

LabelHub 将任务配置、数据导入、动态表单、多人标注、AI 预审、人工复核、质量改进和结果导出组织成可追溯的 Web 工作流。系统包含业务后端、AI 预审 `agent/` 与交互式标注助手 `agent_zfr/`，由后端掌握业务状态与授权。

当前源码覆盖以下主流程：

1. Owner 创建数据集、发布 Schema，配置任务、人员范围、题量与贡献分规则。
2. Labeler 领取作业，按表单作答、保存草稿并正式提交；打回项可修改后重新提交。
3. 后端按任务设置创建 AI Review Job，或直接进入人工审核。
4. AI 预审 Agent 经后端领取作业，使用 Responses API 生成受约束的结构化结果，并回写校验后的结果与执行快照。
5. Reviewer 在三栏工作台查看样本、答案、AI 建议和证据，执行通过、打回、直接修订或升级争议。
6. 人工反馈形成训练参考或独立金标；Owner 生成规则候选，经独立金标 A/B 评测与发布门禁后显式发布。
7. Owner 通过看板、审核日志和时间线追踪进度与质量，并导出符合业务状态的数据。

答题页还提供独立的 ReAct 标注助手：解释规范、主动澄清、读取当前草稿并提出字段建议。建议经标注员确认后合入本地草稿，再沿既有保存和提交流程持久化。

## 2. 部署方式与访问说明

系统支持两条部署路线：

| 路线 | 组成与发布入口 |
| --- | --- |
| Qoder Sites 托管前端 | 托管 `frontend/dist`，通过公开构建参数连接既有后端；见 [Qoder 前端发布说明](https://github.com/Qiang0129/Qoder_competition/blob/main/docs/qoder-sites-frontend-release.md) |
| Docker Compose 完整部署 | 编排 backend、agent、agent-zfr、MySQL、Redis、前端及网关，由部署入口提供 HTTPS；见 [完整部署指南](https://github.com/Qiang0129/Qoder_competition/blob/main/docs/deployment-labelhub.md) |

实际访问地址、已部署提交、迁移版本、模型和邮件可用性，以对应环境的配置、部署回执及现场验收为准。历史发布记录用于追溯，不作为当前运行状态的证明。

账号由配置和邀请注册产生：初始 Owner 与机器账号使用显式初始化配置；Owner／Reviewer 可通过受控邀请注册，Labeler 通过注册进入系统。生产环境关闭演示用户，本提交包不提供固定生产密码或默认演示密码。

建议在桌面浏览器完成 Owner 管理、模板设计、批量审核和导出；移动端可用于轻量标注、查看和状态确认。具体页面、交互和移动端表现由部署后的实际测试确认。

## 3. 提交包结构

```text
submission/
  README.md                 提交包入口，也是文档中心 README 的正文
  演示说明.md               演示路线与操作说明
  API文档/
    接口文档.md             接口维护记录与联调说明
  相关文档/
    基础技术文档.docx      系统技术说明与示例
    关键技术点.md          核心机制、业务边界和源码入口
    阶段计划.md            实施前的增量计划
    阶段实现.md            实际实现与验证记录
    问题点归档.md          已发现问题与处理记录
```

当前架构入口为仓库 [docs/LabelHub_frame.pdf](https://github.com/Qiang0129/Qoder_competition/blob/main/docs/LabelHub_frame.pdf)，文档中心以“系统架构图.pdf”提供直接预览和下载。前端构建需要完整仓库，保留 `frontend/`（含 `public/development-process/`）、`submission/`、`docs/LabelHub_frame.pdf`、`docs/QoderCN开发记录截图xhq.zip`、`docs/QoderCN开发记录截图zfr.zip` 和 `关于.md` 的相对关系。

本轮前端目标版本为 `0.1.8`。文档中心“相关文档 → 过程截图”合并展示 35 张开发记录：xq1 至 xq4 四张在最前面，随后是按原主题及编号排列的 xhq 28 张、zfr 3 张。来源标签依次使用“xq 开发过程”“xhq 开发过程”“zfr 开发过程”，支持缩略图、大图翻页、缩放、适配宽度、长图完整滚动和单张原图下载；两份原 ZIP 保留字节原样，包含原有 31 张记录，可单独下载；新增四张 xq 图片通过大图中的“下载原图”获取。“打包当前目录”在过程截图目录中包含这两份原 ZIP，“打包全部资料”共 11 份文件，不再重复打包解压后的 PNG。截图是历史开发记录，界面、配置和账号状态以当前文档及实际部署为准。

推荐阅读顺序：

1. 本 README：了解系统范围、角色和交付边界。
2. [系统架构图](https://github.com/Qiang0129/Qoder_competition/blob/main/docs/LabelHub_frame.pdf)、[基础技术文档](https://github.com/Qiang0129/Qoder_competition/blob/main/submission/%E7%9B%B8%E5%85%B3%E6%96%87%E6%A1%A3/%E5%9F%BA%E7%A1%80%E6%8A%80%E6%9C%AF%E6%96%87%E6%A1%A3.docx)和 [关键技术点](https://github.com/Qiang0129/Qoder_competition/blob/main/submission/%E7%9B%B8%E5%85%B3%E6%96%87%E6%A1%A3/%E5%85%B3%E9%94%AE%E6%8A%80%E6%9C%AF%E7%82%B9.md)：理解架构、机制与源码依据。
3. [接口文档](https://github.com/Qiang0129/Qoder_competition/blob/main/submission/API%E6%96%87%E6%A1%A3/%E6%8E%A5%E5%8F%A3%E6%96%87%E6%A1%A3.md)：了解接口分组和前后端联调边界。
4. [演示说明](https://github.com/Qiang0129/Qoder_competition/blob/main/submission/%E6%BC%94%E7%A4%BA%E8%AF%B4%E6%98%8E.md)：选择验收路线。
5. [阶段计划](https://github.com/Qiang0129/Qoder_competition/blob/main/submission/%E7%9B%B8%E5%85%B3%E6%96%87%E6%A1%A3/%E9%98%B6%E6%AE%B5%E8%AE%A1%E5%88%92.md)、[阶段实现](https://github.com/Qiang0129/Qoder_competition/blob/main/submission/%E7%9B%B8%E5%85%B3%E6%96%87%E6%A1%A3/%E9%98%B6%E6%AE%B5%E5%AE%9E%E7%8E%B0.md)和 [问题归档](https://github.com/Qiang0129/Qoder_competition/blob/main/submission/%E7%9B%B8%E5%85%B3%E6%96%87%E6%A1%A3/%E9%97%AE%E9%A2%98%E7%82%B9%E5%BD%92%E6%A1%A3.md)：追溯功能演进与问题处理。

## 4. 系统角色与业务闭环

### 4.1 Owner

Owner 负责项目配置、任务发布、质量追踪和结果交付。

- 数据集：导入 JSON、JSONL／NDJSON、CSV 和基础 XLSX，分页查看样本、追加导入；删除受任务绑定与历史引用约束。
- 模板：设计动态 Schema，配置字段、校验、条件联动和嵌套布局，发布版本供任务使用。
- 任务：配置参与范围、题量、截止时间、贡献分规则与 AI 预审行为，执行发布、暂停、恢复等操作。
- AI 规则：管理版本、反馈样本、训练参考和金标，比较候选、运行评测并显式发布；历史版本可复制为候选后重新评测发布。
- 审核管理：查看审核员负载、人工裁决、日志与题目时间线。
- 看板与导出：跟踪任务进度和质量，创建 JSON、JSONL、CSV、XLSX 导出任务并下载结果。
- 模型与邀请：按权限维护模型配置和预审主备路由，创建 Owner／Reviewer 邀请。

建议验收：导入样本 → 发布模板 → 创建并发布任务 → 分配人员 → 查看审核与看板 → 导出交付数据。

### 4.2 Labeler

Labeler 负责领取任务、保存和提交结构化答案，并处理返修。

- 概览、任务市场、我的任务、贡献统计和截止提醒。
- 按任务 Schema 渲染的答题页、附件、字段校验与问题上报。
- 串行草稿保存、修订与上下文校验、草稿箱及批量提交。
- 打回意见查看、修改后重新提交，以及当前作业范围内的 AI 辅助。

建议验收：领取任务 → 打开题目 → 保存草稿并重新进入 → 正式提交 → 对打回项完成返修。字段建议的应用和撤销应保留当前草稿一致性。

### 4.3 Reviewer

Reviewer 保留人工最终裁决权，AI 结果作为参考。

- 个人审核概览、任务队列和三栏审核工作台。
- 同屏查看样本、答案、AI 结果与证据。
- 通过、打回、直接修订与升级争议；符合条件的最终人工操作采集反馈，争议升级本身不是监督标签。
- 题目时间线、争议处置与审核统计。

建议验收：打开待审任务 → 对照样本和答案裁决 → 检查状态与时间线 → 跟踪返修或争议处理。

### 4.4 AI Reviewer 与 AI 预审 Agent

AI Reviewer 是 Web 角色，预审 Agent 是独立机器服务，两者职责不同。

- AI Reviewer 查看预审看板、队列、执行详情与趋势，并按权限管理模型配置和主备路由。
- 后端保存 MySQL AI Review Job 队列，提供创建、领取、心跳、完成、失败、取消和重试等操作。
- `agent/` 使用 `system_agent` 身份经后端接口领取作业，不直接写业务数据库。
- 领取带租约和 `runToken`，回写检查当前执行身份；模型输出经结构、评分和证据校验后写入结果快照。
- 预审链路使用 Responses API；模型优先读取后端 active 配置，环境变量可作为兜底。
- AI 预审完成后仍进入人工审核，AI PASS 不自动成为人工最终通过。

建议验收：在启用预审的任务中提交 → 检查队列与执行结果 → 查看失败原因和受控重试 → 在 Reviewer 工作台确认结果可追溯。规则发布另需完成独立金标评测和门禁。

### 4.5 ReAct 标注助手

`agent_zfr/` 通过后端代理向答题页提供 SSE 交互，模型侧使用 Chat Completions 流式协议。

- 根据当前作业快照读取题目、Schema、草稿与返工意见，按权限校验答案、加载规范并生成待确认建议。
- 支持主动提问、运行中补充指令、工具状态展示、会话恢复、上下文刷新与压缩。
- 复核模式按授权开放本人历史检索、个人规范草稿和规范／字段／证据方向的只读子 Agent；基础模式不开放全部高级工具。
- 字段与规范建议须用户确认，并经过来源证据、作业快照和版本冲突检查；子 Agent 权限收窄，不直接提交正式答案。
- 会话事件可持久化到 MySQL 专用表，较长工具结果可独立落盘并分页读取。

建议验收：在有权限的作业中提出问题 → 查看工具或澄清状态 → 预览字段建议并确认应用 → 修改草稿后核对旧建议保护 → 切换历史会话。历史落盘需另外确认数据库与迁移正常。

## 5. 部署架构与持久化

### 5.1 服务组成

| 部件 | 默认内部端口或职责 |
| --- | --- |
| frontend | React 静态构建；本地开发 5173、预览 4173；Compose 前端容器使用 80 |
| backend | 8080；认证授权、业务状态、Schema、标注审核、反馈评测、看板与导出 |
| agent | 8091；异步 AI 预审、规则试运行与结构化结果校验 |
| agent-zfr | 8092；ReAct 标注助手、工具、规范与会话管理，对应源码目录 `agent_zfr/` |
| MySQL 8 | 业务数据、作业队列、规则、反馈评测、模型配置及助手会话事件 |
| Redis 7 | 登录会话、密码重置验证码及相关短期状态 |
| db-migrate | migrate profile 下单独执行，按版本应用 SQL 并记录 `schema_migrations` |

### 5.2 网络与路径

- 传统同机方案使用 `/labelhub/` 和 `/labelhub/api` 等子路径，按部署指南配置宿主机入口与 Nginx。
- Qoder Sites 方案使用独立前端站点，API 指向既有后端公开入口；构建参数见发布说明。
- 当前 Compose 默认将 backend 绑定到宿主 `127.0.0.1:18082`，前端 profile 绑定到 `127.0.0.1:18080`；它们与源码直跑端口不同。
- MySQL、Redis 和两个 Agent 默认处于内部网络；前端深层路由需 SPA fallback，公开入口使用 HTTPS。
- `VITE_APP_BASE_PATH`、`VITE_API_BASE_URL`、`VITE_APP_VERSION`、`VITE_TURNSTILE_SITE_KEY` 在前端构建时确定，修改后必须重新构建。

### 5.3 数据与文件持久化

需要按部署配置保存数据库、Redis、附件、导出、助手工具结果、规范目录及必要的部署配置。Compose 已有相应数据库和文件卷配置；个人规范目录的持久化与备份应另行确认，不将容器可写层视为备份。

数据库迁移源文件在 `backend/src/main/resources/db/migration/`。部署使用 `db-migrate` 前，须按指南准备 `infra/db/migration/` 并核实已有库基线。迁移成功后才登记版本，已有业务库缺少登记表时不得直接重放全部脚本。

`LABELHUB_MODEL_CONFIG_SECRET` 用于模型凭据加密，应长期稳定并安全备份；更换会影响已有密钥解密。助手可在存储异常时仍提供部分聊天能力，启动或聊天成功不等于历史已持久化。

## 6. 技术栈概览

- 前端：React 18、TypeScript 6、Vite 8、Ant Design 6、React Router 7、Formily、dnd-kit、Recharts、React Markdown 与 remark-gfm。
- 业务后端：Java 21、Spring Boot 3.4.5、Spring Web／Security／JDBC／Validation、Spring Data Redis、Spring Mail、MySQL Connector/J、Apache POI、Springdoc OpenAPI。
- AI 预审：独立 Spring Boot Worker、Responses API 客户端、结构化结果解析与确定性校验。
- 标注助手：独立 Spring Boot SSE 服务、Chat Completions 工具循环、会话事件和上下文管理、可选 OpenTelemetry。
- 基础设施：MySQL 8、Redis 7、Docker Compose、Nginx、Cloudflare Turnstile；具体依赖与运行方式以源码和配置为准。

## 7. 接口与文档入口

业务后端内部接口使用 `/api` 前缀，公开 API 前缀取决于部署入口配置。源码直跑默认 Swagger UI 为 `http://127.0.0.1:8080/swagger-ui/index.html`，OpenAPI JSON 为 `http://127.0.0.1:8080/v3/api-docs`；生产公开与否由入口策略决定。

主要接口分组：

- 认证与用户：登录、注册、退出、当前用户、邀请与密码重置。
- Owner：任务、Schema、数据集、AI 规则、反馈／金标／评测发布、审核管理、看板、导出与模型路由。
- Labeler：市场、任务、草稿、提交、返修、附件、问题上报、LLM 触发及助手代理。
- Reviewer：队列、工作台、人工裁决、争议和审核统计。
- AI Reviewer：预审队列、作业管理、看板、模型配置及路由；机器领取与回写接口另受机器身份约束。
- 标注助手：会话、SSE、上下文刷新、澄清、建议确认、历史与规范；内部接口受服务令牌和对象权限控制。
- 文件：附件与导出下载、导出下载确认。

详细契约见 [接口文档](https://github.com/Qiang0129/Qoder_competition/blob/main/submission/API%E6%96%87%E6%A1%A3/%E6%8E%A5%E5%8F%A3%E6%96%87%E6%A1%A3.md)、当前 Controller、Swagger/OpenAPI 和 `frontend/src/api/`。AI 预审与标注助手专题分别见 [预审索引](https://github.com/Qiang0129/Qoder_competition/blob/main/docs/ai-review/README.md)和 [助手索引](https://github.com/Qiang0129/Qoder_competition/blob/main/docs/agent-extension/README.md)。

## 8. 部署后验收建议

以下是部署后的建议检查项，实际完成范围和结果应由验收记录确认。Qoder 按约定只负责拉取、构建、部署及回报，线上页面与业务测试由用户执行。

### 8.1 基础可用性

1. 使用实际发布地址打开首页、文档中心、关于页与登录页。
2. 刷新工作台深层路由，确认 SPA 回退正常。
3. 完成 Turnstile 登录；按配置验证邀请、注册和邮件找回密码。
4. 检查技术文档、Word 和架构 PDF 的预览与下载。
5. 按需要检查桌面与移动端布局、滚动和交互。

### 8.2 业务闭环

1. Owner 导入少量样本、发布模板、配置贡献分和参与范围后发布任务。
2. Labeler 领取作业，保存草稿并重新进入，检查进度与答案一致。
3. 在有权限的任务中检查助手澄清、工具状态和建议确认；普通人工流程可单独验收。
4. 正式提交后，按任务设置检查 AI 队列或直接人工审核路径。
5. Reviewer 完成通过、打回、修订和争议处置，核对时间线与返修状态。
6. Owner 检查反馈、训练参考与独立金标，评测候选并按门禁显式发布。
7. 检查看板、贡献统计与导出结果，核对文件内容和下载状态。

涉及真实模型的项目需配置有效凭据并单独验收；规则准确率变化需由适用金标与固定运行环境的评测证明。

### 8.3 运维与发布边界

完整部署环境可在已准备好的 `infra/` 目录检查：

```bash
docker compose --env-file .env ps
docker compose --env-file .env logs --tail=120 backend agent agent-zfr
```

首次初始化、已有库升级和含迁移更新按 [完整部署指南](https://github.com/Qiang0129/Qoder_competition/blob/main/docs/deployment-labelhub.md)执行。Qoder 前端发布按 [前端发布说明](https://github.com/Qiang0129/Qoder_competition/blob/main/docs/qoder-sites-frontend-release.md)使用 Node.js 22.22.0，在 `frontend/` 执行 `npm ci --no-audit --no-fund`、`npm run build`，发布 `frontend/dist`。

本文件、技术 Markdown、Word 与架构 PDF 都参与前端资源构建。更新提交资料后必须重新构建，不能复用旧静态包；普通前端文档更新不需要操作数据库、迁移或后端进程。

## 9. 安全与生产配置要求

- 关闭演示用户，显式初始化 Owner 与机器账号；普通账号、角色、对象归属和任务状态由后端校验。
- 为实际站点配置 Turnstile、邮件及 HTTPS，限制数据库和 Redis 的网络访问。
- 两个 Agent 的机器账号与登录令牌需和后端一致；后端调用助手、预审试运行分别使用各自匹配的内部令牌。
- 使用强随机且长期稳定的模型配置加密根密钥；数据库、Redis、邮件、模型 API Key 和服务端 secret 不进入仓库或公开 `VITE_*` 构建变量。
- 按业务需要保护日志、备份、会话事件与文件目录，核验恢复能力及个人规范的持久化。

## 10. 当前边界

1. AI 预审提供质量信号和可追溯结果，人工 Reviewer 保留最终裁决；助手建议也须用户确认。
2. 反馈用于候选规则、评测与人工发布，不代表模型权重微调或自动上线。
3. 导入、附件、导出和模型调用受请求大小、超时、存储和供应商可用性限制。
4. 训练参考与独立金标隔离；评测结果只适用于相应任务、Schema、样本与模型环境。
5. 运行版本、实际账号、模型可用性和测试覆盖以部署配置与回执为准，源码或文档更新不等同于线上更新。
6. 完整源码、持久化数据、部署配置与必要凭据应分别管理；本提交包不包含私密运行配置。
