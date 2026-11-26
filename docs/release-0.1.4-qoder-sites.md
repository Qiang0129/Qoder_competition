# LabelHub 0.1.4 发布记录

2026-11-25 已将后端和两个 Agent 部署到本机 WSL2 Ubuntu，继续使用 Qoder Sites 上已发布的前端。源码基线为 `fc98fa16a8e7a3a587644f5ffdf5d186e5d15f89`；前端、backend、agent、agent-zfr 均为 `0.1.4`。

## 发布内容

- Qoder Sites：`https://labelhub-5qonwgo2h42.qoder.zone/`，公开页面返回 200；发布资源显示版本 `0.1.4`，API 基址仍是 `https://qoder-labelhub.scuccs.me/labelhub/api`。
- WSL backend、agent、agent-zfr 使用独立镜像 `labelhub-backend:0.1.4-fc98fa1`、`labelhub-agent:0.1.4-fc98fa1`、`labelhub-agent-zfr:0.1.4-fc98fa1`，镜像标签记录版本与源码提交。
- Compose、Nginx 网关和 V1–V37 迁移脚本已同步到 `/home/lab18/labelhub/infra`。没有启动本地前端容器；MySQL、Redis 和 Agent 均没有宿主机端口映射，backend 只绑定 `127.0.0.1:18082`。
- Cloudflare Tunnel 继续将域名转发到内部 `api-gateway`；数据库、Redis 和 Agent 服务不对公网开放。

## 数据库与回滚

- 升级前一致性备份位于 `/home/lab18/labelhub/backups/release-20261125-final-20261125-204145/labelhub-final.sql.gz`，已通过 gzip 完整性和 dump 完成标记检查。原部署文件也保存在同目录，`.env` 权限为 600。
- 备份恢复到隔离 MySQL 后完成 V31–V37 迁移演练。正式库随后按顺序登记 V1–V37，共 37 个版本；新增 4 张表、7 个字段检查通过，V34 已发布规则指针异常数为 0，V35 路由初始化为预期默认值。
- V37 将旧奖励口径换算为贡献分；正式库当前没有任务或作业数据。迁移时在同一 MySQL 事务中完成数据转换和 V37 登记。
- 保留了原 `wsl-local` 镜像和 MySQL 数据卷。若需回滚 V37，必须先停止写入并从迁移前备份恢复数据；只切换旧镜像不足以回滚数据口径。

## 验收结果与边界

- backend、agent、agent-zfr、网关、Tunnel、MySQL 和 Redis 均处于运行状态；backend 镜像标签均核对为 `0.1.4` 和源码提交 `fc98fa16a8e7a3a587644f5ffdf5d186e5d15f89`。
- 公网 API 验收通过：根路径返回相对 308、未登录 `/auth/me` 返回 401、Qoder 站点来源的 CORS 预检获准、非本站来源被拒绝。
- backend 只绑定本机 `18082`；Agent、MySQL、Redis、网关和 Tunnel 均无宿主机端口映射。
- backend 共 481 项测试：470 通过、11 跳过；agent 90 项通过；agent-zfr 5 项通过、3 项跳过。跳过项需要专用 MySQL 测试连接，本次没有对正式库运行测试写入。
- WSL 中模型 API Key 仍是占位配置，真实 AI 预审、反馈优化和标注助手模型流未做端到端验收。真实 Turnstile 登录也未通过浏览器生成令牌验证；没有使用测试令牌冒充真实登录验收。

具体构建、迁移与静态产物检查记录保存在仓库 `output/` 下的对应日志和报告中；运行时凭据仅留在 WSL `.env`，未复制到本仓库。
