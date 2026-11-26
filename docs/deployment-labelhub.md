# LabelHub Docker Compose 生产部署说明

本文说明传统的前后端同机部署：前端容器和后端服务都运行在同一台服务器，由宿主机 Nginx 提供 `https://www.scu-gpt.top/labelhub` 子路径入口。目标服务器为 Ubuntu 24.04、Docker Compose v5，且宿主机 Nginx 已管理 HTTPS 证书。此路线与 Qoder Sites 托管前端、WSL2 本机后端的部署方式不同；后者请参阅仓库内的 [Qoder 前端发布说明](qoder-sites-frontend-release.md)及 [0.1.6 WSL 发布记录](release-0.1.6-qoder-sites.md)。

## 1. 镜像构建与推送

在本地或 CI 中从仓库根目录构建并推送 Docker Hub 镜像：

```bash
export DOCKERHUB_USER=your-dockerhub-user
export LABELHUB_IMAGE_TAG=0.1.0

docker buildx build --platform linux/amd64 -f backend/Dockerfile \
  -t docker.io/$DOCKERHUB_USER/labelhub-backend:$LABELHUB_IMAGE_TAG \
  --push .

docker buildx build --platform linux/amd64 -f agent/Dockerfile \
  -t docker.io/$DOCKERHUB_USER/labelhub-agent:$LABELHUB_IMAGE_TAG \
  --push .

docker buildx build --platform linux/amd64 -f agent_zfr/Dockerfile \
  -t docker.io/$DOCKERHUB_USER/labelhub-agent-zfr:$LABELHUB_IMAGE_TAG \
  --push .

docker buildx build --platform linux/amd64 -f frontend/Dockerfile \
  --build-arg VITE_APP_BASE_PATH=/labelhub/ \
  --build-arg VITE_API_BASE_URL=/labelhub/api \
  --build-arg VITE_TURNSTILE_SITE_KEY=your-turnstile-site-key \
  --build-arg VITE_DEMO_VIDEO_URL= \
  -t docker.io/$DOCKERHUB_USER/labelhub-frontend:$LABELHUB_IMAGE_TAG \
  --push .
```

## 2. 服务器准备

1. 创建 swap，1.6 GiB 内存服务器建议至少 2 GiB：

```bash
sudo fallocate -l 2G /swapfile
sudo chmod 600 /swapfile
sudo mkswap /swapfile
sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
```

2. 准备部署目录并放入仓库中的 `infra/`：

```bash
sudo mkdir -p /opt/labelhub
sudo chown "$USER:$USER" /opt/labelhub
cd /opt/labelhub
```

确保部署目录内包含仓库中的 `infra/docker-compose.yml`、`infra/nginx.conf`、`infra/nginx-qoder-sites.conf`、`infra/.env`，以及数据库迁移目录 `infra/db/migration/V*.sql`。如果从仓库根目录复制，可以执行：

```bash
mkdir -p /opt/labelhub/infra/db
cp infra/docker-compose.yml /opt/labelhub/infra/
cp infra/nginx.conf /opt/labelhub/infra/
cp infra/nginx-qoder-sites.conf /opt/labelhub/infra/
cp -a backend/src/main/resources/db/migration /opt/labelhub/infra/db/
```

3. 复制 `infra/env.example` 为 `infra/.env`，填写真实密码、Docker Hub 镜像、Turnstile、LLM 和初始 Owner：

```bash
cp infra/env.example infra/.env
chmod 600 infra/.env
```

必须替换的值包括：

- `LABELHUB_BACKEND_IMAGE` / `LABELHUB_AGENT_IMAGE` / `LABELHUB_AGENT_ZFR_IMAGE` / `LABELHUB_FRONTEND_IMAGE`
- `LABELHUB_MYSQL_ROOT_PASSWORD` / `LABELHUB_DB_PASSWORD` / `LABELHUB_REDIS_PASSWORD`
- `LABELHUB_AUTH_TURNSTILE_SECRET_KEY`
- `LABELHUB_AUTH_SERVICE_LOGIN_TOKEN`
- `LABELHUB_AGENT_INTERNAL_TOKEN`
- `LABELHUB_INITIAL_OWNER_USERNAME` / `LABELHUB_INITIAL_OWNER_PASSWORD`
- `LABELHUB_SYSTEM_AGENT_PASSWORD`
- `LABELHUB_MODEL_CONFIG_SECRET`
- `LABELHUB_LLM_BASE_URL` / `LABELHUB_LLM_API_KEY` / `LABELHUB_LLM_MODEL`
- `VITE_DEMO_VIDEO_URL` 可选；如需在文档中心播放演示视频，填外部可访问的视频 URL。

agent_zfr 的会话库（`agent_sessions` / `agent_session_events`）与 backend 是同一个 `labelhub` 库。容器内由 `docker-compose.yml` 把 `LABELHUB_DB_USERNAME` / `LABELHUB_DB_PASSWORD` 透传给 `LABELHUB_ZFR_DB_*`；本地直跑时 agent_zfr 也会回落到这两个变量，因此只要给 backend 配好数据库密码，agent 不需要重复配置。若只给 backend 配了密码，agent 会用空密码连接，聊天仍然可用但历史不会落盘，启动日志会打印 `assistant session store unavailable` 并给出对应动作。

`LABELHUB_AGENT_INTERNAL_TOKEN` 是 backend 与 agent_zfr 共用的服务间令牌；agent_zfr 的其余选项（例如 `LABELHUB_AGENT_ASSISTANT_ENABLED`、`LABELHUB_ZFR_*` 和 `LABELHUB_AGENT_ZFR_JAVA_OPTS`）见 `infra/env.example`，按需调整即可。

## 3. 首次初始化与启动

从 `infra/` 目录执行。首次启动应用栈时显式列出 backend、两个 Agent、前端与 API 网关；前端位于 `frontend` profile，命令需启用该 profile。`api-gateway` 用于网关接入，`cloudflared` 位于 `tunnel` profile，默认不会启动：

```bash
cd /opt/labelhub/infra
docker compose --env-file .env --profile frontend pull
docker compose --env-file .env up -d mysql redis
docker compose --env-file .env --profile migrate run --rm db-migrate
docker compose --env-file .env --profile frontend up -d backend agent agent-zfr frontend api-gateway
```

`api-gateway` 没有指定 profile；本指南显式列出它以确保启动。若使用不带服务名的 `docker compose up -d`，Compose 也会启动该默认服务。`cloudflared` 属于 `tunnel` profile，除非显式启用，否则不会启动。

`db-migrate` 使用官方 `mysql:8.0` 客户端镜像，并从部署目录挂载 `/opt/labelhub/infra/db/migration/V*.sql`。迁移会显式选择 `labelhub` 数据库，并按版本号顺序执行尚未记录的迁移。迁移容器会创建 `schema_migrations` 运维表，记录已执行版本，避免后续升级时重复运行旧 SQL。当 `LABELHUB_DEMO_USERS_ENABLED=false` 时，迁移结束后会禁用 `owner`、`labeler`、`reviewer`、`demo` 演示账号，后端首次启动会创建正式 Owner，并独立 upsert `system_agent` 机器账号。

后续普通重启只需要：

```bash
cd /opt/labelhub/infra
docker compose --env-file .env --profile frontend pull
docker compose --env-file .env --profile frontend up -d backend agent agent-zfr frontend api-gateway
```

如果此前启用了 Cloudflare Tunnel，再单独启用 `tunnel` profile 启动或更新它；未配置 Tunnel token 时不要执行此命令：

```bash
docker compose --env-file .env --profile tunnel up -d cloudflared
```

新增迁移后，再单独执行一次：

```bash
docker compose --env-file .env --profile migrate run --rm db-migrate
```

### 已有库升级与基线化

迁移容器靠 `schema_migrations` 判断哪些脚本跑过。**如果库里有业务表却没有这张登记表**（早期 README 的「逐个灌 SQL」方式建出来的库就是这样），容器会拒绝执行并退出，不会盲目从 V1 重放——重放会撞上非幂等脚本（如 `V23__compact_schema_tables.sql` 的 `ADD COLUMN`）而中途失败，留下半迁移状态。

此时按下面三步处理：

1. **备份**：

   ```bash
   docker compose --env-file .env exec mysql sh -c \
     'mysqldump --ssl-mode=DISABLED -uroot -p"$MYSQL_ROOT_PASSWORD" --single-transaction --databases labelhub' \
     > labelhub-backup-$(date +%Y%m%d).sql
   ```

2. **核实结构实际到达的版本**。逐个检查各版本引入的表或列是否存在，例如：

   ```bash
   docker compose --env-file .env exec mysql sh -c 'mysql --ssl-mode=DISABLED -uroot -p"$MYSQL_ROOT_PASSWORD" -N -B labelhub -e "
     SELECT \"V25_owner_invitations\", COUNT(*) FROM information_schema.TABLES
       WHERE TABLE_SCHEMA=\"labelhub\" AND TABLE_NAME=\"owner_invitations\"
     UNION ALL SELECT \"V26_agent_sessions\", COUNT(*) FROM information_schema.TABLES
       WHERE TABLE_SCHEMA=\"labelhub\" AND TABLE_NAME=\"agent_sessions\"
     UNION ALL SELECT \"V27_lease\", COUNT(*) FROM information_schema.COLUMNS
       WHERE TABLE_SCHEMA=\"labelhub\" AND TABLE_NAME=\"ai_review_jobs\" AND COLUMN_NAME=\"lease_expires_at\";"'
   ```

   取「标记已存在的最高版本」作为基线。上例若 V25 为 1、V26 与 V27 为 0，则基线是 25。

3. **显式基线化后重跑**。容器会把 V1..V25 只登记不重放，再正常执行 V26 及之后：

   ```bash
   LABELHUB_DB_BASELINE_VERSION=25 \
     docker compose --env-file .env --profile migrate run --rm db-migrate
   ```

`LABELHUB_DB_BASELINE_VERSION` 只在「无登记表 + 有业务表」时生效，必须是纯数字，非法值直接报错退出。库已有登记表时该变量被忽略，正常增量升级不受影响。**基线号填错会导致该版本的脚本被跳过、结构缺失，所以第 2 步的核实不能省。**

基线化只需做一次。之后库有了登记表，常规升级直接跑 `db-migrate` 即可。

## 4. Nginx 子路径接入

将 `infra/nginx.conf` 的内容放入宿主机 Nginx 中 `www.scu-gpt.top` 的 HTTPS `server` 块内，然后检查并重载：

```bash
sudo nginx -t
sudo systemctl reload nginx
```

该片段只新增：

- `/labelhub/` -> `127.0.0.1:18080`
- `/labelhub/api/` -> `127.0.0.1:18082/api/`

MySQL、Redis、Agent、API 网关只在 Docker 网络内通信；backend 宿主机端口统一为 `18082`，frontend 宿主机端口为 `18080`，二者均只绑定本机，不需要对公网开放。Qoder Sites 的构建参数见 [Qoder 前端发布说明](qoder-sites-frontend-release.md)；现有 API 网关、Cloudflare Tunnel 和 WSL 部署状态见 [0.1.6 发布记录](release-0.1.6-qoder-sites.md)。

## 5. 验证

```bash
docker compose --env-file .env ps
docker compose --env-file .env logs --tail=120 backend
docker compose --env-file .env logs --tail=120 agent
curl -I https://www.scu-gpt.top/labelhub/
curl -I https://www.scu-gpt.top/labelhub/login
```

浏览器验证：

1. 打开 `https://www.scu-gpt.top/labelhub/`。
2. 刷新 `/labelhub/login`、`/labelhub/owner/tasks` 等深层路由。
3. 使用 `.env` 中的正式 Owner 登录。
4. 确认演示账号不可登录。
5. 创建数据集、任务、标注、AI 预审、人工审核和导出，走完最小闭环。

## 6. 已知边界

- 当前单次数据集导入和附件上传仍按后端限制保持 20 MB；5 GB 仅按累计容量规划。
- 1.6 GiB 内存只适合演示部署；长期运行建议升级到至少 4 GiB 内存并增加数据盘。
- `LABELHUB_MODEL_CONFIG_SECRET` 首次保存模型配置后必须长期固定，不能随意更换。


## WSL 模型代理出口（可选）

仅在 WSL/容器直连模型供应商受限、而本机已有可用 HTTP 代理时，叠加 `infra/docker-compose.wsl-proxy.yml`。标准 Compose 继续适用于直连环境。该覆盖文件复用已有 socat 镜像的固定摘要，不安装或改变全机代理。

先检查现有 `labelhub_labelhub` Docker 网络的网关与子网，填写本机 `.env` 的 `LABELHUB_PROXY_GATEWAY` 和 `LABELHUB_PROXY_SUBNET`。WSL 当前实例分别为 `172.25.0.1` 与 `172.25.0.0/16`，其他机器不能照抄。`LABELHUB_PROXY_PORT` 默认 17897，`LABELHUB_WSL_PROXY_PORT` 默认 7897；将 `COMPOSE_FILE=docker-compose.yml:docker-compose.wsl-proxy.yml` 写入 WSL `.env` 后，常规 `docker compose --env-file .env` 会包含该覆盖文件。显式指定 `-f` 时必须同时指定这两个文件。

`model-proxy` 使用宿主机网络，但仅绑定 LabelHub 网桥网关并限制来源网段，转发到 WSL 回环代理，不配置公网端口映射。三个应用通过已有 `JAVA_OPTS` 设置 HTTP/HTTPS JVM 代理；内部服务、回环地址与 Turnstile 验证主机保持直连，原有内存参数保留。这些 JVM 参数作用于未列入绕过名单的外部 HTTP/HTTPS 请求，不限定为模型地址。

模型连通性应从 LabelHub Docker 网络内验证：未携带认证访问供应商返回 401 可以证明网络可达，但不能代替有效 Key 和模型生成验收。代理健康检查只检查监听；必须保持本机 Clash 运行。网桥重建导致网关或网段变化时，更新上述变量并重建代理与三个应用。本轮实际部署、备份和回滚边界见 `docs/release-0.1.5-qoder-sites.md`。
