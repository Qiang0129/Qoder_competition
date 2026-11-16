# Agent 扩展方案（已废弃）

> **状态：已废弃，仅作历史留档。归档日期 2026-11-12。**
>
> 本文描述的“基于 Qoder Agent SDK 替换预审执行器”方案已放弃并回退。原因：SDK 只能走本机 `qodercli` 与 Qoder 账号鉴权，无法注入前端模型配置页填写的 `apiBaseUrl / apiKey / modelName / reasoningEffort`，不满足后端自动化审核的运行方式。
>
> 现行方案改为自研进程内 Agent Runtime，见 [开发记录.md](../../../开发记录.md) 中「2026-11-06 自研 Agent Runtime（替代 Qoder SDK）」。以下章节保留原文，不再更新。

## 1. 目标与边界

本方案分两个阶段：

1. **第一阶段（本次）**：把当前 `labelhub-agent` 的 AI 预审执行器替换为 Qoder Agent SDK，保持现有 Job 契约、后端接口、规则快照和结果结构不变。
2. **第二阶段（后续）**：在替换稳定后，再评估工具调用、Skill、MCP、多步审核、Qoder 配置界面等扩展能力。

第一阶段只解决“谁来执行预审”的问题，不改变业务链路，不新增数据库表，不新增 HTTP 接口。

## 2. 当前实现

当前 Agent 是一个独立 Spring Boot Worker：

- 启动入口：`agent/src/main/java/com/labelhub/agent/AgentApplication.java`
- 主循环：`AiReviewWorker` 使用固定线程池轮询 `POST /api/ai-review/jobs/claim-next`
- 单任务流程：领取 Job → `ResponsesLlmClient` 调一次 Responses API → `AiReviewOutputParser` 解析 JSON → `complete` 或 `fail`
- 模型配置：优先读取后端 active 模型配置，缺失时回退 `LABELHUB_LLM_*`
- 输出：各维度分数、总分、`PASS / NEED_HUMAN_REVIEW / REJECT`、评语、风险标签、证据、原始响应、模型名、耗时

现有 Worker 与后端之间已经有稳定契约，替换时应尽量只改 `agent/` 内部。

## 3. 选型结论

第一阶段采用 **Qoder Agent SDK（Java）**，不走 Cloud Agents。

原因：

- 现有 Agent 是 Java 进程，Java SDK 可以直接嵌入，不需要新增 Node/Python 边车。
- 第一阶段只需要单轮“输入审核材料 → 输出结构化结论”，一次性 `query()` 足够。
- Cloud Agents 适合长任务、云端沙箱和高并发托管，但会引入外部 Session、SSE、数据出境和网络依赖，放到第二阶段评估。

已确认的 SDK 信息：

| 项目 | 内容 |
| --- | --- |
| Maven 坐标 | `com.qoder.sdk:qoder-agent-sdk` |
| 当前版本 | `0.2.3` |
| 运行要求 | JRE 8+，Agent 主工程仍是 Java 21 |
| 运行依赖 | 核心包零第三方运行时依赖；Java SDK 首次启动会下载 `qodercli` 并缓存 |
| 认证 | PAT（`Auth.accessToken` / `Auth.accessTokenEnv`）、服务账号 Key（`Auth.serviceAccountKey`）、本机 CLI 登录态（`Auth.qoderCli`） |
| 一次性调用 | `QoderClient.query(OneShotQueryRequest)` |
| 多轮会话 | `QoderClient.openSession(SessionOptions)` + `QoderSession` |
| 消息流 | `QoderQuery.messages()` / `QoderSession.messages()`，通过 `MessageCursor` 或 `consume` 消费 |
| 配置 | `SessionOptions.Builder` 支持 `workingDirectory`、`systemPrompt`、`maxTurns`、`tools`、`allowedTools`、`disallowedTools`、`permissionMode`、`modelSelection`、`controlRequestTimeoutMs`、`resolveModelTimeoutMs` |

关键限制：Qoder SDK 主要面向编码 Agent，默认具备文件、命令、搜索、MCP 等工具能力，并没有当前 Responses API 那样的 `json_schema` 强制结构化输出。因此第一阶段必须显式关闭工具、限制轮次，并增加严格的 JSON 解析与校验。

## 4. 总体架构

第一阶段引入一层很薄的 provider 抽象，保留直连 LLM 作为回滚路径：

```text
AiReviewWorker
    |
    v
ReviewEngine（接口）
    |-- ResponsesReviewEngine  -> 现有 ResponsesLlmClient（回滚用）
    |-- QoderReviewEngine      -> QoderClient.query() -> qodercli -> Qoder 模型服务
                                     |
                                     v
                              QoderReviewOutputParser
                                     |
                                     v
                              AiReviewLlmResult
                                     |
                                     v
                        BackendClient.complete / fail
```

`AiReviewWorker` 只依赖 `ReviewEngine`，不再直接依赖 `ResponsesLlmClient`。这样既能切换 provider，也便于用 Fake 实现做 Worker 单元测试。

## 5. 第一阶段：替换方案

### 5.1 依赖与模块改动

在 `agent/pom.xml` 增加：

```xml
<dependency>
  <groupId>com.qoder.sdk</groupId>
  <artifactId>qoder-agent-sdk</artifactId>
  <version>0.2.3</version>
</dependency>
```

新增或调整的类：

| 文件 | 作用 |
| --- | --- |
| `agent/llm/ReviewEngine.java` | 预审执行接口，输入 Job，输出 `AiReviewLlmResult` |
| `agent/llm/ResponsesReviewEngine.java` | 包装现有 `ResponsesLlmClient`，行为保持不变 |
| `agent/llm/QoderReviewEngine.java` | 使用 Qoder SDK 执行一次预审 |
| `agent/llm/QoderRuntime.java` | Qoder 客户端、认证、运行时初始化与关闭 |
| `agent/parser/QoderReviewOutputParser.java` | 从 Qoder 文本结果中提取并校验 JSON |
| `agent/config/QoderProperties.java` | Qoder 配置，也可以并入 `AgentProperties` |
| `agent/jobs/QoderRuntimeInitializer.java` | 启动时预安装/校验 `qodercli`，失败快速退出 |

`AiReviewWorker` 的改动：

- 构造参数从 `ResponsesLlmClient` 改为 `ReviewEngine`
- `pollOnce` 中的调用、失败上报、完成回写逻辑保持不变
- 错误摘要仍使用 `LLM_CALL_FAILED: <detail>` 或新增 `QODER_*` 前缀

### 5.2 配置

`application.yml` 增加 provider 开关和 Qoder 配置：

```yaml
labelhub:
  llm:
    # qoder | responses，默认 responses，验证通过后再切 qoder
    provider: ${LABELHUB_LLM_PROVIDER:responses}
  qoder:
    # pat | service-account | cli
    auth-mode: ${LABELHUB_QODER_AUTH_MODE:pat}
    access-token: ${LABELHUB_QODER_ACCESS_TOKEN:}
    access-token-env: ${LABELHUB_QODER_ACCESS_TOKEN_ENV:LABELHUB_QODER_ACCESS_TOKEN}
    service-account-key: ${LABELHUB_QODER_SERVICE_ACCOUNT_KEY:}
    model: ${LABELHUB_QODER_MODEL:}
    cli-path: ${LABELHUB_QODER_CLI_PATH:}
    runtime-cache-dir: ${LABELHUB_QODER_RUNTIME_CACHE_DIR:/app/data/qoder-runtime}
    runtime-download-policy: ${LABELHUB_QODER_RUNTIME_DOWNLOAD_POLICY:allow}
    working-dir: ${LABELHUB_QODER_WORKING_DIR:/app/data/qoder-work}
    timeout-ms: ${LABELHUB_QODER_TIMEOUT_MS:180000}
    control-request-timeout-ms: ${LABELHUB_QODER_CONTROL_TIMEOUT_MS:30000}
    resolve-model-timeout-ms: ${LABELHUB_QODER_RESOLVE_MODEL_TIMEOUT_MS:60000}
    max-turns: ${LABELHUB_QODER_MAX_TURNS:1}
    debug: ${LABELHUB_QODER_DEBUG:false}
```

约束：

- `access-token` 只从环境变量或密钥管理服务注入，不写入仓库、日志、镜像层。
- 使用 `SecretValue.of(...)` 包装，避免异常日志打印明文。
- `model` 留空时使用 SDK 默认模型；配置后通过 `ModelSelection.staticModel(ModelId.of(model))` 指定。
- `cli-path` 为空时由 SDK 托管下载；离线部署时指定预装 CLI 或 `ManagedRuntimeOptions.localArchive`。
- `runtime-download-policy=disallow` 时禁止运行时下载，必须在镜像或主机预装 CLI。

### 5.3 Qoder 客户端初始化

单例 `QoderClient`，由 Spring 管理生命周期：

```java
QoderClient client = QoderClient.builder()
    .auth(resolveAuth())
    .managedRuntime(ManagedRuntimeOptions.builder()
        .cacheDirectory(Path.of(runtimeCacheDir))
        .downloadPolicy(downloadPolicy)
        .build())
    .projectDirectory(Path.of(workingDir))
    .build();
```

认证解析：

```java
Auth auth = switch (authMode) {
  case "pat" -> StringUtils.hasText(accessTokenEnv)
      ? Auth.accessTokenEnv(accessTokenEnv)
      : Auth.accessToken(SecretValue.of(accessToken));
  case "service-account" -> Auth.serviceAccountKey(SecretValue.of(serviceAccountKey));
  case "cli" -> Auth.qoderCli();
  default -> throw new IllegalStateException("unsupported qoder auth mode: " + authMode);
};
```

启动顺序：

1. `QoderRuntimeInitializer` 先执行，调用 `client.installRuntime()` 或校验 `cli-path`，失败时打印明确原因并停止 Worker。
2. `AiReviewWorker` 再启动线程池，避免每个线程重复触发运行时下载。
3. 应用关闭时调用 `QoderClient.close()`。

### 5.4 单次预审流程

每次处理 Job 时：

1. 用规则快照和 Job 数据构造 Prompt。
2. 创建一次性查询请求。
3. 消费消息流，等待 `ResultMessage`。
4. 解析最终文本为预审 JSON。
5. 映射为 `AiReviewLlmResult` 并回写后端。

核心调用形态：

```java
SessionOptions.Builder options = SessionOptions.builder()
    .workingDirectory(Path.of(workingDir))
    .systemPrompt(systemPrompt)
    .maxTurns(1)
    .tools(List.of())
    .allowedTools(List.of())
    .disallowedTools(List.of(
        "Bash", "Read", "Write", "Edit", "Grep", "Glob", "WebFetch", "WebSearch"))
    .permissionMode(PermissionMode.DONT_ASK)
    .includePartialMessages(false)
    .controlRequestTimeoutMs(controlRequestTimeoutMs)
    .resolveModelTimeoutMs(resolveModelTimeoutMs);

if (StringUtils.hasText(model)) {
  options.modelSelection(ModelSelection.staticModel(ModelId.of(model)));
}

OneShotQueryRequest request = OneShotQueryRequest.builder()
    .prompt(prompt)
    .options(options.build())
    .build();

try (QoderQuery query = client.query(request)) {
  // 通过 MessageCursor 或 consume 读取消息
  // 收到 ResultMessage 后取 result() / usage() / errors()
}
```

执行约束：

- `tools(List.of())` 是主要限制，禁止 Agent 使用文件、命令和搜索工具。
- `permissionMode(DONT_ASK)` 作为第二道防线，未授权操作直接拒绝。
- `maxTurns(1)` 保证只做一轮审核，不进入自主多步循环。
- `workingDirectory` 指向专用的空目录，不指向仓库或数据目录。
- `systemPrompt` 明确角色、输入边界和“只输出 JSON”的要求。
- 整个查询增加墙钟超时；超时后 `query.close()` 终止 qodercli 进程并上报失败。
- 并发数继续使用 `AiReviewWorker` 现有线程池，但初始建议限制为 1~2，观察 qodercli 进程的内存和 CPU 占用。

### 5.5 Prompt 与输出契约

Prompt 由三部分组成：

1. **System Prompt**：固定角色约束。
   - 你是 LabelHub 的 AI 预审员，只审核标注答案质量。
   - 不评价原始数据本身。
   - 不使用工具、不读写文件、不执行命令。
   - 只输出一个 JSON 对象，不要 Markdown 代码块，不要额外解释。
2. **User Prompt**：复用现有模板。
   - `taskTitle`
   - `rawPayload`
   - `answer`
   - `schema`
   - `rule`（规则快照）
3. **输出契约**：把与现有 Responses 路径一致的 JSON Schema 以文本形式附在 Prompt 中，明确字段：
   - `scores`：对象，key 必须与规则维度完全一致
   - `totalScore`：0~100
   - `decision`：`PASS | NEED_HUMAN_REVIEW | REJECT`
   - `comment`：字符串
   - `riskFlags`：字符串数组
   - `evidence`：字符串数组

规则模板为空时继续回退 `agent/prompts/ai-review-default.md`，评分口径继续回退 `agent/prompts/ai-review-scoring-instructions.md`。

`QoderReviewOutputParser` 的行为：

1. 优先取 `ResultMessage.result()`；为空时取最后一条 `AssistantMessage.getText()`。
2. 去除 Markdown 代码围栏。
3. 从文本中提取第一个平衡的 JSON 对象，允许前后有少量说明文字。
4. 使用 Jackson 解析。
5. 校验：
   - 所有规则维度都存在，且分数在 `0..maxScore` 范围内
   - `totalScore` 存在且在 `0..100` 范围内；缺失时按权重计算
   - `decision` 归一化为大写枚举
   - `riskFlags`、`evidence` 为数组
6. 校验失败抛出 `QoderOutputInvalidException`，Worker 上报 `QODER_OUTPUT_INVALID`。

不建议第一阶段要求模型调用自定义 `submit_review` 工具，因为这会引入 MCP Server 或自定义工具注册，超出“先替换”的范围。第二阶段再评估用工具调用替代文本解析。

### 5.6 结果映射

Qoder 结果映射到现有 `AiReviewLlmResult`：

| 字段 | 来源 |
| --- | --- |
| `scores` | 解析后的 `scores` |
| `totalScore` | 解析后的 `totalScore`，缺失时按规则权重计算 |
| `decision` | 解析后的 `decision` |
| `comment` | 解析后的 `comment` |
| `riskFlags` | 解析后的 `riskFlags` |
| `evidence` | 解析后的 `evidence` |
| `rawResponse` | Qoder 最终文本、`ResultMessage.usage()`、模型名、消息类型摘要 |
| `modelName` | 配置的 Qoder 模型名；未配置时使用 SDK 返回的模型信息或 `qoder-default` |
| `latencyMs` | 从发起查询到收到 `ResultMessage` 的总耗时 |

`promptSnapshot` 继续传规则快照，保持现有前端“审核 Prompt 模板”展示语义，不把完整原始数据重复写入结果表。

`rawResponse` 建议结构：

```json
{
  "provider": "qoder",
  "model": "configured-model",
  "usage": { "inputTokens": 0, "outputTokens": 0 },
  "resultText": "...",
  "errors": []
}
```

这样后端 `response_json` 可以保留可追溯信息，同时不新增数据库字段。

### 5.7 错误映射

| 异常/场景 | 上报摘要 | 说明 |
| --- | --- | --- |
| `AuthenticationException` | `QODER_AUTH_FAILED: ...` | PAT/SAT 无效或过期，需人工处理 |
| `CliNotFoundException` | `QODER_CLI_NOT_FOUND: ...` | CLI 未安装且禁止下载 |
| `RuntimeInstallException` | `QODER_RUNTIME_INSTALL_FAILED: ...` | 运行时下载/校验失败 |
| `InvalidOptionsException` | `QODER_CONFIG_INVALID: ...` | 配置项非法 |
| `ProtocolException` / `ProtocolVersionMismatchException` | `QODER_PROTOCOL_ERROR: ...` | SDK 与 CLI 协议不兼容 |
| 墙钟超时 | `QODER_TIMEOUT: ...` | 主动关闭查询并上报 |
| JSON 提取/校验失败 | `QODER_OUTPUT_INVALID: ...` | 可重试，但需要关注 Prompt 稳定性 |
| 其他 `QoderException` / 运行时异常 | `QODER_CALL_FAILED: ...` | 通用失败 |

后端 Job 重试策略不变：未超过 `maxRetry` 时重新入队，超过后回落人工审核。

### 5.8 部署改动

Qoder Java SDK 首次启动会下载 `qodercli`，容器需要满足：

- 可写缓存目录：`/app/data/qoder-runtime`
- 可写工作目录：`/app/data/qoder-work`
- 能访问 Qoder 下载站点和模型服务
- 有足够的临时空间和进程权限

`agent/Dockerfile` 调整：

1. 运行镜像建议从 Alpine 改为 Debian 系（如 `eclipse-temurin:21-jre`），降低 `qodercli` 原生二进制与 musl 的兼容风险；实施时以 Qoder CLI 官方运行要求为准。
2. 创建并授权 `/app/data/qoder-runtime`、`/app/data/qoder-work`。
3. 保持 `USER labelhub`，缓存目录必须对运行用户可写。
4. 如构建环境允许联网，可在镜像构建阶段预下载运行时；否则在容器首次启动时下载，并通过 volume 复用缓存。

`infra/docker-compose.yml` 的 `agent` 服务增加：

```yaml
environment:
  LABELHUB_LLM_PROVIDER: ${LABELHUB_LLM_PROVIDER:-qoder}
  LABELHUB_QODER_AUTH_MODE: ${LABELHUB_QODER_AUTH_MODE:-pat}
  LABELHUB_QODER_ACCESS_TOKEN: ${LABELHUB_QODER_ACCESS_TOKEN:?set LABELHUB_QODER_ACCESS_TOKEN}
  LABELHUB_QODER_MODEL: ${LABELHUB_QODER_MODEL:-}
  LABELHUB_QODER_RUNTIME_CACHE_DIR: /app/data/qoder-runtime
  LABELHUB_QODER_WORKING_DIR: /app/data/qoder-work
volumes:
  - labelhub-qoder-runtime:/app/data/qoder-runtime
```

敏感值只放在部署环境的 `.env` 或密钥管理服务中，不提交仓库。

### 5.9 兼容与回滚

- `LABELHUB_LLM_PROVIDER=responses` 时继续走现有 `ResponsesLlmClient`，保留后端模型配置和 `LABELHUB_LLM_*` 回退逻辑。
- `LABELHUB_LLM_PROVIDER=qoder` 时不读取模型 API Key，只使用 Qoder 认证；`getModelRuntimeConfig()` 仍用于读取 `workerConcurrency`。
- 第一阶段不删除 `AiModelConfigService`、模型配置表和前端模型配置页，避免影响现有部署。
- 回滚只需要把 provider 切回 `responses` 并重启 Agent；不需要回滚数据库。
- 镜像继续使用版本 tag，出现问题时可以直接回退到上一版镜像。

### 5.10 现有模型配置页的过渡处理

Qoder 模式下，Agent 使用 Qoder 账号和 `LABELHUB_QODER_MODEL`，现有“模型配置”页不再决定预审模型。第一阶段先在 README 和页面提示中说明：

- “直连 LLM 模式”下该页配置生效。
- “Qoder 模式”下该页仅保留历史配置，实际模型由 Agent 环境变量决定。

第二阶段再决定是否把 Qoder 配置（认证方式、模型、并发、运行目录）纳入后端配置页和数据库，避免第一阶段同时改前后端和数据结构。

## 6. 测试与验收

### 6.1 单元测试

- Prompt 构造：模板变量、规则快照、输出契约都存在。
- `QoderReviewOutputParser`：
  - 纯 JSON
  - Markdown 代码块包裹
  - JSON 前后有说明文字
  - 缺少维度
  - 分数越界
  - 非法 decision
  - 空结果
- `AiReviewWorker` 使用 Fake `ReviewEngine`：
  - 成功回写
  - 失败上报
  - 回写失败
  - 重试路径不回归

### 6.2 集成/冒烟测试

使用真实 PAT 和一条测试标注数据：

1. 设置 `LABELHUB_LLM_PROVIDER=qoder`、`LABELHUB_QODER_ACCESS_TOKEN`、`LABELHUB_QODER_MODEL`。
2. 启动 Agent，确认 `qodercli` 下载/校验成功，Worker 线程池启动。
3. 在页面提交一条开启 AI 预审的标注。
4. 确认 Job 从 `pending → running → succeeded`。
5. 确认 AI 队列能看到分数、决策、评语、风险、证据。
6. 确认 annotation 进入 `reviewing`。
7. 检查 `response_json` 中的 provider、model、usage。

失败路径至少验证：

- 无效 PAT → `QODER_AUTH_FAILED`
- 断开网络 → 运行时下载或调用失败
- 让模型返回非 JSON → `QODER_OUTPUT_INVALID`
- 超时 → `QODER_TIMEOUT`

### 6.3 回归测试

- `LABELHUB_LLM_PROVIDER=responses` 下完整跑通一次预审。
- 并发 2 条 Job，确认 qodercli 进程、内存和结果回写正常。
- 取消 running Job 后，旧 runToken 回写仍被拒绝。
- 前端 Job 队列、结果详情、时间线无回归。

### 6.4 构建验证

```bash
cd agent && mvn -B -q -DskipTests package
cd agent && mvn -B test
```

如修改了前端提示，再执行：

```bash
cd frontend && npm run build
```

## 7. 风险与待确认

| 风险 | 影响 | 应对 |
| --- | --- | --- |
| Qoder SDK 无强制 JSON Schema 输出 | 模型可能返回非 JSON 或格式漂移 | 严格 Prompt + 容错解析 + 本地校验 + 失败重试；第二阶段评估自定义工具 |
| SDK 版本较新（0.2.x） | API 可能变化 | 固定 `0.2.3`，所有调用隔离在 `QoderReviewEngine` |
| 数据出境/外部处理 | 标注数据会发送到 Qoder 模型服务 | 使用测试数据验证；明确合规边界；PAT 最小权限；不记录敏感原文 |
| Token 成本与延迟 | 可能高于直连 Responses | `maxTurns=1`、关闭工具、记录 usage；对比两种 provider 的耗时和费用 |
| qodercli 进程开销 | 并发时内存/CPU 上升 | 初始并发 1~2；监控进程数；必要时增加信号量 |
| 运行时下载失败 | Agent 无法启动 | 启动预检、缓存 volume、支持 `cli-path`/`localArchive` 离线部署 |
| Alpine 兼容性 | qodercli 可能无法运行 | 优先使用 Debian 系基础镜像，冒烟验证 |
| PAT 泄漏 | 高权限凭据风险 | 只从环境变量/密钥管理注入；使用 `SecretValue`；不打印日志；定期轮换 |
| 模型名不可用 | 启动或调用失败 | 模型名可配置；启动时用 `getAvailableModels()` 校验（如版本支持） |

待确认项：

1. 比赛/演示环境是否允许 Agent 访问 Qoder 外部服务。
2. 使用个人 PAT 还是服务账号 Key；配额和计费归属。
3. 目标 Qoder 模型名称及其在 SDK 中的可用性。
4. 容器基础镜像是否可以切换为 Debian 系。
5. 是否接受第一阶段模型配置页暂时只对直连 LLM 模式生效。

## 8. 第二阶段扩展方向

替换稳定后，再按价值排序推进：

1. **Qoder 配置产品化**
   - 在 `ai_model_configs` 增加 `provider_type`、认证方式、Qoder 模型、运行参数。
   - PAT/SAT 继续加密存储，前端只显示掩码。
   - 模型列表通过 SDK `getAvailableModels()` 拉取。
2. **工具调用**
   - 提供只读工具：查询任务统计、读取 schema、检索历史相似标注。
   - 工具全部通过后端 API 或 MCP Server 暴露，不直接访问数据库。
   - 使用 `canUseTool` 做运行时审批和审计。
3. **结构化提交工具**
   - 注册 `submit_review` 工具，参数使用 JSON Schema。
   - 模型必须调用该工具提交结论，替代文本 JSON 解析。
4. **Skill 接入**
   - 把审核规范、行业口径、示例集做成 SKILL.md。
   - 按任务类型选择 Skill，减少 Prompt 膨胀。
5. **多步审核**
   - 先自检、再检索证据、最后给结论。
   - 通过 `maxTurns` 和工具白名单控制步骤上限。
6. **Cloud Agents（可选）**
   - 适合批量离线质检、长任务和云端沙箱。
   - 需要评估 Session/SSE 接入、数据合规和外部依赖。
7. **质量评估**
   - 建立人工金标集，离线比较不同模型、Prompt 和阈值的准确率。
   - 记录 token、延迟、成本、人工采纳率。

## 9. 实施顺序

1. 引入 SDK 和 `ReviewEngine` 抽象，默认仍走 `responses`，确保现有链路不受影响。
2. 实现 `QoderReviewEngine`、认证、运行时初始化和输出解析。
3. 增加单元测试，完成 `mvn test`。
4. 本地用真实 PAT 做单 Job 冒烟。
5. 验证失败路径和并发。
6. 构建 Agent 镜像，验证 qodercli 下载/缓存/权限。
7. 在部署环境把 `LABELHUB_LLM_PROVIDER` 切到 `qoder`。
8. 补充 README、阶段实现、问题归档；第二阶段再更新模型配置页。

## 10. 接口影响

第一阶段不新增或修改任何后端 HTTP 接口：

- Agent 仍调用现有 `claim-next`、`complete`、`fail`、`model-config/runtime`。
- 后端 `AiReviewService` 的校验、状态机、审计和结果结构不变。
- 前端无需改动即可展示 Qoder 产生的预审结果。
- 新增的配置项仅存在于 Agent 运行环境，不属于后端 API。

第二阶段如果增加 Qoder 配置管理接口，先在 `docs/agent-extension/开发记录.md` 记录接口变更；提交发布时再同步 `submission/API文档/接口文档.md`。
