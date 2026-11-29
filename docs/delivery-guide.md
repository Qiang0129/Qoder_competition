# 演示与资料说明

本文件用于把演示和使用时需要查看的资料集中到一个入口，明确各类资料的位置和用途，避免同一份资料在多个入口重复维护。

## 资料覆盖清单

### 源码仓库

- 仓库根目录包含前端、后端、AI Review Agent、数据库迁移脚本、项目文档和说明材料。
- 推荐先阅读根目录 `README.md`，再按需查看 `frontend/`、`backend/`、`agent/`、`docs/` 和 `submission/`。

### README.md

- `README.md` 是项目入口文档。
- 覆盖系统能力、技术栈、目录结构、本地运行、演示账号、API 与文档、部署说明和协作规范。

### 关于.md

- `关于.md` 是公开关于页的产品介绍文档。
- `/about` 页面直接渲染 `关于.md`，面向参赛评委和普通访客说明平台定位、角色协作、AI 预审和演示闭环。
- `submission/README.md` 在 `/docs` 文档中心中渲染，作为开发者和项目资料入口；根目录 `README.md` 只作为本地开发入口。

### 演示视频

- 仓库不包含演示视频大文件，视频按提交渠道单独提供或通过 `VITE_DEMO_VIDEO_URL` 配置外部地址。
- 演示视频建议控制在 5 到 10 分钟。
- 建议覆盖三条主线：
  - Owner 创建模板、导入数据集、发布任务、查看看板与导出。
  - Labeler 领取任务、作答、使用 LLM 助手、提交与处理打回项。
  - AI Reviewer / Reviewer 完成 AI 预审、人工审核、争议处理与审计追踪。
- 如视频文件较大，建议放入 `submission/` 或外部可访问地址，并在演示说明中标明文件名或链接。

### 相关文档

- 项目实施计划：`submission/相关文档/项目实施计划书.docx`。
- 基础技术文档：`submission/相关文档/基础技术文档.docx`。
- 关键技术点：`submission/相关文档/关键技术点.md`。
- 系统架构图：`submission/相关文档/系统架构图.png`。
- Agent 优化路线：`docs/ai-review/路线图.md`。
- Agent 扩展设计：`docs/ai-review/archive/2026-11/旧路线与废弃方案/Agent扩展方案.md`。
- 课题要求原文未随仓库提供，需求范围以 `项目实施计划书.docx` 为准。

### AI Coding 过程记录

- `阶段计划.md` 记录每次实现前的目标、范围、验收标准和约束。
- `阶段实现.md` 记录对应实现内容、验证结果、影响范围和残留事项。
- 两份文档已按主题结构重组，适合并排阅读。

### 基础技术文档

- `基础技术文档.docx` 是技术说明主文档。
- 覆盖项目概述、技术栈、总体架构、目录结构、核心业务流程、数据模型、后端设计、前端设计、AI Review Agent、安全与配置、运行部署、测试验证和风险边界。

### 可访问演示环境

- 前端站点：<https://labelhub-5qonwgo2h42.qoder.zone/>；当前发布目标为 `0.1.8`，实际线上版本与提交以部署回执及用户验收为准。
- 本机 WSL 后端 API：<https://qoder-labelhub.scuccs.me/labelhub/api>；数据库、Redis 与 Agent 仅在 Docker 网络内访问。
- 本地前端默认地址：`http://localhost:5173`。
- 本地后端默认地址：`http://127.0.0.1:8080`。
- Swagger UI 默认地址：`http://127.0.0.1:8080/swagger-ui/index.html`。
- 当前 WSL backend 已发布 `0.1.6`，两个 Agent 保持 `0.1.5`，当前前端交接见 `docs/qoder-sites-frontend-release.md`；`0.1.6` 后端及前端初版、`0.1.5` 网络及安全修复和 `0.1.4` 迁移历史保留在对应发布记录。

### API 文档

- `接口文档.md` 是接口契约和前后端闭环记录主入口。
- Swagger UI 是在线调试入口。
- 根 `README.md` 和 `submission/README.md` 只保留 API 总览和入口，不重复维护完整接口清单。

## 推荐阅读顺序

1. 先读 `README.md`，确认项目能力、运行方式和演示账号。
2. 再读 `基础技术文档.docx`，确认架构、流程、数据模型和关键技术点。
3. 查看 `系统架构图.png`，建立整体模块关系。
4. 查看 `阶段计划.md` 和 `阶段实现.md`，了解 AI Coding 过程与阶段闭环。
5. 查看 `接口文档.md` 和 Swagger UI，核对接口契约。
6. 最后按演示视频或现场答辩路线验证三类角色主流程。

## 说明

- 原 `docs/architecture.md`、`docs/state-machine.md`、`docs/api-docs.md`、`docs/demo-script.md` 已删除，不再保留占位文件；对应内容分别由 `基础技术文档.docx`、源码、`接口文档.md` 和 `submission/演示说明.md` 覆盖。
- 技术说明以 `基础技术文档.docx`、`关键技术点.md`、`submission/README.md`、`接口文档.md` 和源码为准。
- 传统同机部署以 `docs/deployment-labelhub.md`、`infra/docker-compose.yml`、`infra/env.example` 和 `infra/nginx.conf` 为准；Qoder Sites 当前前端发布步骤见 `docs/qoder-sites-frontend-release.md`；WSL 后端 `0.1.6` 的历史发布记录见 `docs/release-0.1.6-qoder-sites.md`。


### 0.1.5 发布提示

模型配置凭据绑定修复已完成回归验证，WSL backend 和两个 Agent 已部署 `0.1.5`，公网 API/CORS 与机器账号登录验证通过。Qoder Sites 前端已显示 `0.1.5`，但公开 bundle 的模型列表请求尚未包含 `configId`，需同步对应前端请求构造修复后再次发布。WSL 已通过独立 `infra/docker-compose.wsl-proxy.yml` 配置受控模型出口，容器无认证模型请求返回 401；有效 Key 和真实生成仍需业务验收。详见 `docs/release-0.1.5-qoder-sites.md`。

### 0.1.6 发布提示

本轮已发布 WSL backend `0.1.6`，新增本人当前已领取作业的只读正式提交进度接口；两个 Agent 无业务变更，继续使用 `0.1.5`，数据库不执行迁移。前端 `0.1.6` 增加末题“完成标注”、修改草稿待办定位及保存并发保护，需同步交接源码或静态产物后发布 Qoder Sites。该功能不自动批量送审；仍须逐题提交，锁定题的未提交修改需要联系管理员。完整验证、产物和回退方式见 `docs/release-0.1.6-qoder-sites.md`。

用户随后选择通过 GitHub 交付源码：让 Qoder 拉取 `main`，从完整仓库在 `frontend/` 构建并发布，具体参数和核验步骤见 `docs/qoder-sites-frontend-release.md`。本机 `output/` 交接包与日志不推送，首次 ZIP 摘要继续保留为历史证据。

### 0.1.7 发布提示（P584，历史）

仓库已迁至 `https://github.com/Qiang0129/Qoder_competition`。该轮同步前端仓库跳转、公开文档中的仓库身份和前端包版本；Qoder 须从新仓库拉取交付回执的完整提交，将 `VITE_APP_VERSION` 同步为 `0.1.7`，从完整仓库重新构建并发布 `frontend/dist`。backend、两个 Agent 和数据库沿用既有部署，线上与业务验收由用户完成；具体构建参数及 Qoder 分工见 `docs/qoder-sites-frontend-release.md`。


### 0.1.8 发布提示

本轮前端增加文档中心“相关文档 → 过程截图”，统一浏览 35 张开发记录（xq1 至 xq4 置顶，来源标记“xq 开发过程”）并下载两份原 ZIP；原 ZIP 保留原有 31 张，新增四张支持单图下载。前端包及锁文件的应用版本更新为 `0.1.8`，依赖版本不变；Qoder 按 `docs/qoder-sites-frontend-release.md` 从新仓库拉取交付的完整提交，以 `VITE_APP_VERSION=0.1.8` 重新构建并发布 `frontend/dist`。仅发布前端，backend、两个 Agent 和数据库沿用既有部署；Qoder 回报实际部署提交、构建与部署结果及地址，线上页面和业务验收由用户完成。
