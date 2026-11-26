# 从 GitHub 发布 Qoder Sites 前端 0.1.6

本机 WSL backend 已上线 0.1.6，两个 Agent 保持 0.1.5；本次只需让 Qoder 从 GitHub 拉取代码并重新打包发布前端，无需执行数据库迁移或重建 WSL 服务。

## 拉取与构建

- 仓库：<https://github.com/Qiang0129/ByteDance_competition>
- 分支：`main`。部署前确认已拉取本轮提交，具体提交号以交付消息及 GitHub 分支记录为准。
- 使用完整仓库，保留 `frontend/`、`submission/`、`关于.md` 的相对路径；首页会读取仓库级公开文档和截图，不能只复制 `frontend/`。
- npm 命令工作目录为 `frontend/`，运行环境使用 Node.js 22.22.0，依赖按 `package-lock.json` 锁定，无需升级。

```sh
git fetch origin
git switch main
git pull --ff-only origin main
cd frontend
npm ci --no-audit --no-fund
npm run build
```

以上命令适用于没有本地改动的部署工作副本；平台自动拉取时使用其现有 Git 集成即可。发布目录为 `frontend/dist`；若平台工作目录已经设为 `frontend`，相应输出目录填写 `dist`。使用仓库的前端 Dockerfile 时，构建上下文应为仓库根目录，以便读取首页公开资料。

## 公开构建参数

在 Qoder 的构建环境中设置以下参数，再执行构建：

| 参数 | 值 |
| --- | --- |
| `VITE_APP_BASE_PATH` | `/` |
| `VITE_API_BASE_URL` | `https://qoder-labelhub.scuccs.me/labelhub/api` |
| `VITE_APP_VERSION` | `0.1.6` |
| `VITE_TURNSTILE_SITE_KEY` | `0x4AAAAAAENC14CgLSJUE7mr` |

SiteKey 是当前站点公开标识。模型 API Key、Turnstile Secret、Tunnel token 和数据库口令继续保留在 WSL，不进入前端环境变量或仓库。已有平台配置若包含旧的 `VITE_APP_VERSION`，须同步为 0.1.6；代码会优先采用该环境变量。

使用前端 Dockerfile 时，将表中四项通过同名 `--build-arg` 显式传入。Dockerfile 默认的 `/labelhub/` 和 `/labelhub/api` 面向传统同机部署，不适用于当前 Qoder 根路径站点；通过 npm 构建时使用平台构建环境变量即可。

沿用 `https://labelhub-5qonwgo2h42.qoder.zone/`、HTTPS、当前 Turnstile 主机设置和单页应用路由回退。API 地址、后端服务、数据库及数据卷不因前端发布改变。

## 本次代码与验收

本次提交包含末题“完成标注”、正式提交进度、待办定位恢复编辑、同标签页同登录会话的串行保存与离开重进保护、390px 顶部操作换行，以及模型列表请求的 `configId` 修复。前端 34 项测试、TypeScript 检查和生产构建此前已通过；浏览器业务与明暗响应式验收共 160 条断言通过，具体范围见 [0.1.6 发布记录](release-0.1.6-qoder-sites.md)。

发布后用新会话确认：

1. 界面版本为 0.1.6，实际加载新脚本。原公开 0.1.5 脚本为 `index-CSVrgZLa.js`，不能仅以已有“完成标注”字样判断代码已经更新。
2. Labeler 末题右下角显示“完成标注”，中间保留逐题“提交审核”。点击完成先等待保存，再 GET `/tasks/{taskId}/assignments/progress`；有待办定位首题，全部正式提交后返回“我的任务”。
3. 修改草稿恢复后能继续输入，修改未重提会降低正式完成数；390px 手机端明暗主题的“重新修改”“退出”“完成标注”完整可用。
4. 编辑已有非启用模型配置获取模型时，实际请求携带该配置的 `configId`。验收不需要发送或展示真实 API Key。

## 产物与验证边界

此前本地 ZIP、产物脚本名及 SHA256 对应首次冻结的公开资料。为支持 GitHub 交付追加了阶段与发布说明，首页嵌入文档发生变化，因此从 GitHub 重新构建的脚本名和摘要可以不同；业务源码和版本仍为已验证的 0.1.6，不应以首次 ZIP 的脚本名作为新构建的唯一判断。

详细测试日志、截图和首次 ZIP 留在本机被忽略的 `output/`，没有推送到 GitHub。仓库保留测试源码、接口文档、发布结果与配置模板。此次交付只追加说明，未改动已验证业务逻辑，因此不重复业务测试；提交前检查差异格式、UTF-8 无 BOM、待提交凭据风险和构建文件完整性。

保存保护不包含跨标签页、跨设备或独立登录会话的编辑锁。真实 Turnstile 登录、模型生成和公开站点发布后的业务联调仍需在目标环境验证。现有大分块体积提示保留，拆包不在本轮范围。

## 2026-11-26 规则版本标签乱码补丁（仍为 0.1.6）

本次只修复前端 AI 预审结果中的“规则名 v版本 · 模型名”显示。历史规则名称已有可恢复的乱码，原适配器对整串重解码时被正常的 ` · ` 分隔符阻断；现按原分隔符分别复用既有修复函数，再原样拼回。审核台、争议详情与 AI Reviewer 作业结果共用该处理，正常名称、模型、评分和决策保持原样。

部署仍按本文前面的 GitHub `main` 拉取、公开构建参数、`frontend/` 构建和 `frontend/dist` 发布流程执行。所有版本号保留 `0.1.6`，无需更换 WSL 镜像、重启 backend/Agent、修改规则数据、重跑 AI 作业或执行数据库迁移。

发布后刷新原有待审记录，确认标签为 `默认质量预审规则 v1 · gpt-6.1-sol`。本次不递增版本号，必须结合平台部署的 Git 提交、新入口脚本与实际标签核验更新，不能只看页面左下角的 `0.1.6`。GitHub 推送完成不等于公开站点已经发布。

本次验证：前端全部 39 项测试与强制 TypeScript 检查通过；Node 22.22.0 离线隔离生产构建、模拟 API 构建均通过，仅保留既有大分块提示。真实 Edge 在本地合成数据上确认历史乱码标签还原、正常名称不变、切题后通过结果与分数不变，暗色主题的标签文本亦正确。测试不连接正式 API，不提交审核；日志与截图保存在本机 `output/reviewer-version-fix/`。
