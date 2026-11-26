# LabelHub 0.1.5 安全修复发布记录

本轮已将 WSL backend、agent、agent-zfr 从 `0.1.4` 更新为 `0.1.5`，修复模型配置查询和保存时可能跨配置复用已保存密钥的问题，并配置受控的模型代理出口。源码工作区包含未提交的安全修复，因此本轮镜像同时保存源码文件摘要，不能只用旧提交号表示完整来源。

## WSL 发布结果

- 三个服务实际运行 `labelhub-backend:0.1.5-fc98fa1`、`labelhub-agent:0.1.5-fc98fa1`、`labelhub-agent-zfr:0.1.5-fc98fa1`，镜像版本均为 `0.1.5`，运行重启次数均为 0。
- 源码基线为 `fc98fa16a8e7a3a587644f5ffdf5d186e5d15f89`，修复文件摘要为 `3bf34e34e4f8fabfa16f9dc16a25a7cb67c4138577c2c05341948e49b7c64bc7`；文件清单见 `output/release-0.1.5-source-manifest.json`。
- 公网检查 4 项通过：API 根路径相对 308、未登录 401、允许 Qoder Sites Origin、拒绝其他 Origin。机器账号登录和 `/api/auth/me` 返回 200，验证会话已退出；预审 Agent 已成功登录并恢复轮询。
- MySQL、Redis、API 网关和模型代理健康；数据库仍登记 V1–V37，共 37 项，本轮没有执行迁移。没有启动本地 frontend 容器或修改其他 Docker 项目。
- backend 仅绑定 `127.0.0.1:18082`；MySQL、Redis 和两个 Agent 不映射宿主机端口。临时构建代理已停止并自动移除。
- 本轮配置备份保存在 `/home/lab18/labelhub/backups/release-0.1.5-20261125-223329/`，原 `0.1.4` 镜像和数据库卷继续保留；此前迁移前数据库备份也保留。

## 代码与前端

- backend、agent、agent-zfr 和 frontend 包版本统一为 `0.1.5`。
- `POST /api/ai-review/model-config/models` 支持可选 `configId`；编辑配置时只解析指定配置，非法 ID 400，不存在 ID 404。
- 留空 Key 只允许沿用同一配置且完整端点和 `useFullUrl` 不变的已保存密钥；换端点、协议、端口、路径或模式必须重新填写 Key。保存和更新路径采用相同约束。
- 前端新建/复制不携带来源配置 ID；编辑真实配置才发送正整数 ID，不发送 `apiKeyMask`。
- 后端凭据绑定回归测试 27 项全部通过；前端请求边界和助手草稿回归共 7 项通过，TypeScript 检查通过。
- 公开站点已显示 `0.1.5`，当前资源为 `/assets/index-CSVrgZLa.js`，但局部请求构造仍只发送 `apiBaseUrl`、`useFullUrl` 和 `apiKey`，尚未包含 `configId`。需同步本地四个前端改动文件后重新发布；不能仅凭全局存在 `configId` 字符串判断此项修复上线。

## 模型列表失败诊断

- Qoder Sites 的 CORS 预检返回 200，POST 已到达 WSL 网关并返回 502；这不是前端直连供应商导致的 CORS。
- 未发送 API Key 的诊断显示 Windows、WSL 和 backend 容器到模型服务 `8317` 的直连均超时；经本机 Clash `7897` 代理可在约 0.5 秒得到 401，证明代理路径可达。
- 已通过独立 `infra/docker-compose.wsl-proxy.yml` 复用本机现有 socat 镜像并固定摘要，仅监听 LabelHub 网桥网关 `172.25.0.1:17897`，限制来源 `172.25.0.0/16`，转发到 WSL 回环地址的 `7897` 代理。未开放公网代理端口。
- 三个 Java 服务通过现有 `JAVA_OPTS` 设置 HTTP/HTTPS 代理；内部服务、回环地址和 `challenges.cloudflare.com` 保持直连。配置备份保留原内存参数与全部凭据，WSL `.env` 权限仍为 600。
- 容器内无认证请求模型 `/v1/models` 返回 401，证明原先超时的出站路径已打通；这不能证明真实 Key 有效或模型生成成功。未使用聊天中已公开的 Key 做验证。
- 代理健康检查只验证监听可连接，模型调用还依赖本机 Clash 和供应商可用；网桥重建导致地址变化时，需重新核对 `.env` 中的网关与网段。JVM 代理会作用于未列入绕过名单的外部 HTTP/HTTPS 请求。

## 部署边界

- 本轮不新增数据库迁移，不重复执行 V37；现有正式库保持 V1–V37。
- 继续保留 MySQL/Redis 数据卷和原 `0.1.4` 镜像以便回滚；回滚代码不能替代对已发生数据变更的恢复。
- 浏览器 DevTools 能看到操作者刚输入的 API Key 属于本机请求可观测性，前端无法对本机 DevTools 隐藏该输入。后端普通配置响应仅返回掩码，真实密钥不得写入日志、localStorage 或公开文档。
- 该修复关闭端点变更时的跨配置凭据复用，不等于全面 SSRF 防护；仍应限制模型管理角色和允许的模型出口。

## 回滚与后续验收

- 本轮没有新增迁移。回滚时先停止本轮三个应用及 `model-proxy`，从本轮配置备份恢复 `.env`，再用基础 Compose 文件启动保留的 `0.1.4` 镜像，并重启 API 网关刷新后端地址；不删除任何数据卷。若需要跨越此前 V37 的数据语义回滚，仍必须使用对应迁移前数据库备份。
- 前端发布后刷新模型管理页，使用已撤销重建后的有效 Key 验证模型列表，再验收 AI 预审和标注助手 SSE；目前已完成网络与部署验证，尚未完成真实模型生成和浏览器 Turnstile 登录的端到端验证。


## 前端交接产物

- 已构建并核验的前端源码补丁包：`output/frontend-0.1.5-model-config-fix.zip`，保留四个改动文件的 `frontend/` 相对路径，并附中文使用说明。同步到 Qoder 的构建来源后再发布。
- 隔离生产构建产物：`output/frontend-0.1.5-dist.zip`；主 bundle 为 `index-Clo2rgk_.js`。已局部确认请求构造器只在有效 ID 下输出 `configId`，且模型列表调用使用该构造器；没有用全局字符串存在性代替功能断言。
- 产物摘要：`output/frontend-0.1.5-handoff.json`；生产构建报告：`output/frontend-build-validation-0.1.5.md`。上述产物未自动发布，不包含 `.env` 或运行凭据。
