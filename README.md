# LabelHub 数据标注平台

LabelHub 是面向多人协作的数据标注与质量管理平台，连接任务配置、动态表单、标注草稿与返修、异步 AI 预审、人工复核、规则评测发布和结果导出。

仓库包含 React 前端、Spring Boot 业务后端，以及职责独立的 AI 预审 `agent/` 和 ReAct 标注助手 `agent_zfr/`。业务状态与授权由后端掌握，AI 提供可追溯建议，Reviewer 和 Owner 保留最终裁决与规则发布权。

本文面向项目了解、本地开发与运行入口。比赛资料见 [submission/README.md](submission/README.md)，技术机制见 [关键技术点](submission/相关文档/关键技术点.md)，完整 API 契约以 Swagger、Controller 和 [接口文档](submission/API文档/接口文档.md) 为准。

## 核心流程

```text
Owner 配置数据集、已发布 Schema、任务、人员与贡献分规则
  → Labeler 领取作业、保存草稿并正式提交
  → 按任务设置进入 AI 预审，或直接进入人工审核
  → Reviewer 参考样本、答案和 AI 结果，执行通过、返修、修订或争议处理
  → Owner 跟踪质量与进度，导出符合状态条件的数据
```

人工裁决还可沉淀为训练参考或独立金标，经候选规则生成、独立金标 A/B 评测和发布门禁后，由 Owner 显式发布规则版本。该流程优化规则与 Prompt，不会自动训练模型或自动替代人工发布。

答题页内的标注助手是独立交互链路：读取当前作业上下文、解释规范、主动澄清并提出字段建议；标注员确认后合入本地草稿，再沿既有保存和提交接口持久化。

## 主要能力

| 工作台或服务 | 当前能力 |
| --- | --- |
| Owner | 任务与贡献分规则、可视化模板和动态 Schema、数据集导入、AI 规则版本、反馈与金标、评测发布、审核管理、看板和导出中心 |
| Labeler | 概览与贡献统计、任务市场、我的任务、结构化答题、串行草稿保存、批量提交、打回返修、附件、问题上报及答题页 AI 辅助 |
| Reviewer | 个人审核概览、任务队列、三栏审核工作台、通过／打回／直接修订／升级争议，以及审核时间线 |
| AI Reviewer | AI 预审看板、作业队列、执行详情、模型配置与预审主备路由 |
| AI 预审 `agent` | 经后端领取 MySQL 作业队列中的 Job，使用 Responses API，支持租约与心跳、结构化输出、证据核验和结果回写 |
| 标注助手 `agent_zfr` | 使用 Chat Completions SSE 执行有界 ReAct 循环，按任务权限读取作业、校验草稿、加载规范并生成待确认建议；支持会话恢复、上下文刷新与压缩，以及复核模式下的本人历史检索和只读子 Agent |

认证包括 Turnstile 登录与注册、Owner／Reviewer 邀请注册、退出和邮件验证码找回密码。前后端均按角色组织入口，后端继续校验对象归属、任务状态与操作权限。

模板、草稿和建议均有结构或修订版本约束，减少切题、并发保存或旧建议覆盖新答案的问题。模型配置支持服务端加密保存密钥及预审主备路由；Owner 和 AI Reviewer 按权限管理配置，机器角色 `system_agent` 不作为普通工作台账号。

更详细的实现、边界和源码入口见 [基础技术文档](submission/相关文档/基础技术文档.docx)与 [关键技术点](submission/相关文档/关键技术点.md)。

## 技术栈

- 前端：React 18、TypeScript、Vite、Ant Design、React Router、Formily、Recharts、dnd-kit。
- 业务后端：Java 21、Spring Boot 3.4.5、Spring Security、Spring JDBC、Spring Data Redis、Spring Mail、Springdoc OpenAPI。
- AI 预审：独立 Spring Boot Worker，使用 OpenAI-compatible Responses API。
- 标注助手：独立 Spring Boot SSE 服务，使用 Chat Completions 流式协议、工具运行时、规范按需加载和可配置的会话事件存储。
- 存储与部署：MySQL 8、Redis 7、持久化文件目录、Docker Compose 和 Nginx；具体依赖以各模块锁文件、`pom.xml` 和部署配置为准。

## 目录结构

```text
frontend/                    Web 前端、角色工作台与公开文档中心
  images/                    前端图片资源
  public/sample-datasets/    示例数据
backend/                     权威业务 API、认证授权、数据库迁移与业务测试
agent/                       AI 预审 Worker、规则试运行与模型结果校验
agent_zfr/                   ReAct 标注助手、工具与规范、会话和上下文管理
infra/                       Docker Compose、环境变量示例、Nginx 与部署配置
docs/                        部署发布、系统架构及专题文档
submission/                  比赛资料、接口文档、技术文档和阶段记录
```

## 本地启动

### 1. 环境与配置约定

- Node.js 推荐使用与 Qoder 发布一致的 **22.22.0**，使用配套 npm 和仓库锁文件安装前端依赖。
- 三个 Java 模块使用 **Java 21** 与各自的 Maven Wrapper。
- 本地准备可访问的 **MySQL 8**、**Redis 7**；以下示例按 MySQL `3306`、Redis `6379`、数据库 `labelhub` 说明。
- 每个服务在独立终端启动。环境变量需要在对应终端分别设置；不同示例中说明相同的密码或令牌，必须填写同一个实际值。
- 下列密码、令牌、模型端点均为待替换占位值。真实值保存在本地环境或部署配置中，不提交到仓库。`infra/env.example` 面向容器部署，其中 `/app/...` 路径不应照搬到本机源码运行。

### 2. 数据库与账号准备

数据库迁移源文件位于 `backend/src/main/resources/db/migration/`，需按版本顺序执行，并在成功后登记到 `schema_migrations`。应用启动不代替迁移，助手历史、评测、反馈、模型路由和贡献分都依赖完整迁移链。

首次部署、已有库升级及缺少登记表的基线化，按 [部署指南](docs/deployment-labelhub.md)执行。Compose 的 `db-migrate` 会处理版本登记；部署目录须包含指南要求的 `infra/db/migration/`，源文件从上述后端目录复制。已有业务库先备份并核实版本，迁移失败时停止，不得继续登记或重放整套脚本。

Compose 默认不发布 MySQL 和 Redis 的宿主端口。若在宿主机直接运行 Java 服务，需要另行准备可访问的数据库和 Redis，不能直接使用 Compose 内部服务名或假定本机端口已经开放。

下面采用显式初始化的 Owner 与机器账号，关闭演示用户。README 不维护固定演示密码；已有环境的账号应以实际初始化配置为准。

### 3. 启动业务后端

从仓库根目录打开终端，替换占位值后执行：

```powershell
cd backend
$env:LABELHUB_DB_URL='jdbc:mysql://127.0.0.1:3306/labelhub?useUnicode=true&characterEncoding=utf8&connectionCollation=utf8mb4_unicode_ci&serverTimezone=Asia/Shanghai&useSSL=false&allowPublicKeyRetrieval=true'
$env:LABELHUB_DB_USERNAME='你的数据库用户'
$env:LABELHUB_DB_PASSWORD='你的数据库密码'
$env:LABELHUB_REDIS_HOST='127.0.0.1'
$env:LABELHUB_REDIS_PORT='6379'
$env:LABELHUB_REDIS_PASSWORD='你的Redis密码（未设置则留空）'
$env:LABELHUB_DEMO_USERS_ENABLED='false'
$env:LABELHUB_INITIAL_OWNER_ENABLED='true'
$env:LABELHUB_INITIAL_OWNER_USERNAME='你的Owner用户名'
$env:LABELHUB_INITIAL_OWNER_PASSWORD='你设置的12至72位Owner强密码'
$env:LABELHUB_SYSTEM_AGENT_ENABLED='true'
$env:LABELHUB_SYSTEM_AGENT_USERNAME='system_agent'
$env:LABELHUB_SYSTEM_AGENT_PASSWORD='你设置的12至72位机器账号强密码'
$env:LABELHUB_MODEL_CONFIG_SECRET='随机生成并固定保存的模型配置加密根密钥'
$env:LABELHUB_AUTH_SERVICE_LOGIN_TOKEN='各机器服务共用的强随机登录令牌'
$env:LABELHUB_AGENT_INTERNAL_TOKEN='后端与标注助手共用的强随机内部令牌'
$env:LABELHUB_AI_REVIEW_PREVIEW_TOKEN='后端与预审服务共用的强随机预览令牌'
.\mvnw.cmd spring-boot:run
```

源码本地配置默认使用 Turnstile 测试参数；对外运行必须配置成与实际前端站点匹配的 site key 和后端 secret。邮件找回密码还需要有效的 `LABELHUB_MAIL_*` 配置。模型配置加密根密钥应在首次保存模型凭据前设置，已有加密数据后不得随意更换。

默认 API 地址为 `http://127.0.0.1:8080`，Swagger UI 为 `http://127.0.0.1:8080/swagger-ui/index.html`，OpenAPI JSON 为 `http://127.0.0.1:8080/v3/api-docs`。

### 4. 按需启动两个 Agent

只验证人工标注与审核时，可以暂不启动两个 Agent，并使用关闭 AI 预审的任务。启用 AI 能力时，先启动后端，再分别启动所需服务。

**AI 预审 Agent**，默认端口 `8091`：

```powershell
cd agent
$env:LABELHUB_BACKEND_BASE_URL='http://127.0.0.1:8080'
$env:LABELHUB_AGENT_USERNAME='system_agent'
$env:LABELHUB_AGENT_PASSWORD='与后端机器账号一致的密码'
$env:LABELHUB_AGENT_SERVICE_LOGIN_TOKEN='与后端AUTH_SERVICE_LOGIN_TOKEN一致的值'
$env:LABELHUB_AGENT_PREVIEW_TOKEN='与后端AI_REVIEW_PREVIEW_TOKEN一致的值'
$env:LABELHUB_PROMPTS_DIR=(Join-Path $PWD 'prompts')
$env:LABELHUB_LLM_BASE_URL='供应商的API基地址'
$env:LABELHUB_LLM_API_KEY='你的模型API Key'
$env:LABELHUB_LLM_MODEL='支持Responses的模型名'
$env:LABELHUB_LLM_WIRE_API='responses'
.\mvnw.cmd spring-boot:run
```

**ReAct 标注助手**，默认端口 `8092`：

```powershell
cd agent_zfr
$env:LABELHUB_BACKEND_BASE_URL='http://127.0.0.1:8080'
$env:LABELHUB_ZFR_BACKEND_USERNAME='system_agent'
$env:LABELHUB_ZFR_BACKEND_PASSWORD='与后端机器账号一致的密码'
$env:LABELHUB_ZFR_SERVICE_LOGIN_TOKEN='与后端AUTH_SERVICE_LOGIN_TOKEN一致的值'
$env:LABELHUB_ZFR_INTERNAL_TOKEN='与后端AGENT_INTERNAL_TOKEN一致的值'
$env:LABELHUB_ZFR_DB_URL='与后端相同的完整JDBC地址'
$env:LABELHUB_ZFR_DB_USERNAME='你的数据库用户'
$env:LABELHUB_ZFR_DB_PASSWORD='你的数据库密码'
$env:LABELHUB_ZFR_PROMPTS_DIR=(Join-Path $PWD 'prompts')
$env:LABELHUB_ZFR_SKILLS_DIR=(Join-Path $PWD 'skills')
$env:LABELHUB_LLM_BASE_URL='供应商的API基地址'
$env:LABELHUB_LLM_API_KEY='你的模型API Key'
$env:LABELHUB_LLM_MODEL='支持Chat Completions工具调用与流式输出的模型名'
.\mvnw.cmd spring-boot:run
```

两个 Agent 优先使用后端 active 模型配置，`LABELHUB_LLM_*` 用于环境兜底。同一模型服务同时承担两种能力时，须支持 Responses 与 Chat Completions SSE；不要把两个 Agent 当成可任意切换协议的同一服务。

服务令牌的对应关系为：

| 调用链路 | 需要一致的配置 |
| --- | --- |
| 两个 Agent 登录后端 | 后端 `LABELHUB_AUTH_SERVICE_LOGIN_TOKEN` = 预审 `LABELHUB_AGENT_SERVICE_LOGIN_TOKEN` = 助手 `LABELHUB_ZFR_SERVICE_LOGIN_TOKEN`；同时仍需正确的机器账号与密码 |
| 后端调用标注助手 | 后端 `LABELHUB_AGENT_INTERNAL_TOKEN` = 助手 `LABELHUB_ZFR_INTERNAL_TOKEN` |
| 后端调用预审试运行／评测 | 后端 `LABELHUB_AI_REVIEW_PREVIEW_TOKEN` = 预审 `LABELHUB_AGENT_PREVIEW_TOKEN` |

各组令牌分别生成。后端助手入口由 `LABELHUB_AGENT_ASSISTANT_ENABLED` 和 `LABELHUB_AGENT_BASE_URL` 控制，本地默认连接 `http://localhost:8092`。助手会话默认使用 MySQL；能聊天不等于历史已落盘，还需确认数据库连接与迁移正常。

### 5. 启动与构建前端

从仓库根目录另开终端：

```powershell
cd frontend
npm ci --no-audit --no-fund
$env:VITE_APP_BASE_PATH='/'
$env:VITE_API_BASE_URL='/api'
npm run dev
```

默认开发地址为 `http://localhost:5173`，Vite 将 `/api` 代理到 `http://127.0.0.1:8080`；后端地址不同时可用 `VITE_DEV_PROXY_TARGET` 调整。生产预览需先执行 `npm run build`，再执行 `npm run preview`，默认地址为 `http://localhost:4173`，还需为 API 配置实际可达的入口。

`VITE_APP_BASE_PATH`、`VITE_API_BASE_URL`、`VITE_APP_VERSION` 和 `VITE_TURNSTILE_SITE_KEY` 是公开构建参数。根路径、子路径和跨域 API 的取值需与部署方式一致；服务端 secret、服务令牌和模型 API Key 不得放入 `VITE_*`。

## 部署与发布

- **完整应用部署**：按 [Docker Compose 部署指南](docs/deployment-labelhub.md)准备镜像、环境变量、数据库迁移和持久化目录，再启动 backend、agent、agent-zfr、前端与 API 网关。容器内部端口和宿主机映射端口以 Compose 为准。
- **Qoder Sites 托管前端**：按 [Qoder 前端发布说明](docs/qoder-sites-frontend-release.md)使用完整仓库、Node.js 22.22.0 和锁文件重新构建。发布目录为 `frontend/dist`；平台工作目录若为 `frontend`，则填写 `dist`。此路线复用既有后端，不需要随前端文档更新操作数据库或两个 Agent。

根 README 面向源码仓库；文档中心的 README 正文来自 `submission/README.md`，关于页正文来自 `关于.md`。这些网页资料及技术 Markdown、Word 和架构图会被前端打包为预览或下载资源，修改后需重新构建并部署前端，线上展示才会更新。

## 常用入口

| 路径 | 用途 |
| --- | --- |
| `/`、`/docs`、`/about`、`/login` | 公开首页、多资源文档中心、关于页、登录与注册 |
| `/owner/tasks`、`/owner/templates`、`/owner/templates/designer` | 任务、模板与模板设计器 |
| `/owner/datasets`、`/owner/ai-review` | 数据集；AI 规则、反馈、金标、评测与版本发布 |
| `/owner/review`、`/owner/dashboard`、`/owner/export` | 审核管理、看板与导出中心 |
| `/owner/settings/model` | Owner 模型配置与预审主备路由 |
| `/labeler`、`/labeler/market`、`/labeler/my-tasks` | 标注员概览、任务市场与我的任务 |
| `/labeler/drafts`、`/labeler/returned`、`/labeler/answer/:assignmentId` | 草稿箱、打回项及含标注助手的答题页 |
| `/reviewer`、`/reviewer/ai`、`/reviewer/ai/:taskId`、`/reviewer/disputes` | 审核概览、任务队列、任务审核工作台与争议样本 |
| `/ai-reviewer`、`/ai-reviewer/queue`、`/ai-reviewer/settings/model` | AI 预审看板、队列及模型配置 |

各角色工作台还提供对应前缀的外观设置。页面入口不替代后端授权，访问仍需匹配角色、对象归属和业务状态。

## 常用检查

按改动范围选择检查，在对应模块目录运行：

```powershell
# frontend/
npm run build

# backend/、agent/、agent_zfr/ 各自目录
.\mvnw.cmd test

# 仓库根目录
git diff --check
```

前端业务测试位于 `frontend/tests/`，三个 Java 模块测试位于各自的 `src/test/`。构建成功不代表数据库、外部模型、真实邮件或线上交互已完成验收。

## 文档入口

开发与发布：

- [Docker Compose 部署指南](docs/deployment-labelhub.md)：完整应用部署、迁移与已有库基线化。
- [Qoder 前端发布说明](docs/qoder-sites-frontend-release.md)：前端构建参数、完整仓库要求与发布边界。
- [资料索引](docs/delivery-guide.md)：推荐阅读顺序与交付资料导航。
- [AGENTS.md](AGENTS.md)：仓库协作与文档维护规范。

提交与技术资料：

- [submission/README.md](submission/README.md)：比赛提交包入口与系统说明，也是文档中心的资源之一。
- [演示说明](submission/演示说明.md)：演示路线与注意事项。
- [关于.md](关于.md)：公开关于页正文。
- [系统架构图](docs/LabelHub_frame.pdf)：PDF 架构图，可在线预览与下载。
- [基础技术文档](submission/相关文档/基础技术文档.docx)：系统技术说明与示例。
- [关键技术点](submission/相关文档/关键技术点.md)：核心技术机制、边界与源码入口。
- [接口文档](submission/API文档/接口文档.md)：接口维护记录，完整契约以 Swagger 和 Controller 为准。
- [AI 预审专题](docs/ai-review/README.md)：`agent/` 的路线图、开发记录与归档入口。
- [标注助手专题](docs/agent-extension/README.md)：`agent_zfr/` 的设计、工具和上下文管理资料。

维护记录：[阶段计划](submission/相关文档/阶段计划.md)、[阶段实现](submission/相关文档/阶段实现.md)、[问题归档](submission/相关文档/问题点归档.md)。

## 注意事项

- 生产环境关闭演示用户，配置独立的初始 Owner 与机器账号，并妥善保存数据库、Redis、Turnstile、邮件、服务令牌和模型配置加密根密钥。
- 附件、导出、数据库及助手工具输出需按部署配置持久化；个人规范目录也需按运行方式安排备份与持久化，不能将容器可写层当作备份。
- AI 预审通过不等于人工最终通过，字段或规范建议也须用户确认。反馈训练参考与独立金标隔离，规则候选须经评测和显式发布。
