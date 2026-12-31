# 拾光日记 DayTrace 自建同步服务端

轻量单进程同步服务：**仅 Python 标准库**（无第三方依赖），SQLite 存元数据，对象本体存本地磁盘。
服务端只存客户端加密后的**密文对象**，不解密、不解析日记正文；对象键是随机 ID 与密钥化标识，不含正文信息。

> 验证状态（如实标注）：服务端已在本机用 Python 3.12 直接运行并通过 `server/tests/` 全部真实 HTTP 测试；
> **Docker 镜像与 Compose 尚未实机验证**（开发机无 Docker），首次部署请按本文「排障」逐项确认。

## 功能一览

- 管理员初始化：环境变量或 CLI 显式创建，**无默认账号/密码**；已有管理员后环境变量被忽略，不会重置密码。
- 用户认证：密码 PBKDF2-HMAC-SHA256 + 随机盐；每台设备登录发独立令牌，库内只存令牌 SHA-256 哈希，可逐设备撤销（`GET /v1/devices`、`DELETE /v1/devices/{id}`、登出即撤销当前令牌）。
- 空间隔离：每个同步空间独立，令牌所属用户不是成员时一律返回 404，不泄露空间存在性。
- 不可变对象：`PUT` 必须带条件头——`If-None-Match: *`（putIfAbsent，已存在返回 412 不覆盖）或 `If-Match: "<etag>"`（条件提交，etag 为内容 SHA-256，并发改动返回 412）；无条件覆盖返回 428。
- 分页列举增量：按键字典序游标分页（`prefix/cursor/limit`），另支持 `sinceSeq` 按写入序号增量拉取。
- 附件上传下载：附件即 `blobs/` 前缀对象，同一套接口；下载支持 `Range` 断点续传。附件存储后端当前仅本地磁盘；`DAYTRACE_ATTACHMENT_STORE=s3` 为**预留配置接口、尚未实现**，设置后启动会明确报错，不会静默改用本地盘。
- 限制与防护：单对象大小上限、每空间配额（507）、按令牌限流与登录限流（429 + `Retry-After`）、对象键白名单校验 + 落盘文件名取键的 SHA-256（路径遍历结构上不可能）、令牌与密码永不写入日志（访问日志只记路由模板与状态码）。
- 健康检查 `GET /healthz`、能力与版本协商 `GET /v1/meta`、数据迁移版本（SQLite `user_version`，拒绝用旧程序打开新 schema）、备份/恢复/完整性检查 CLI。

## 快速开始（Docker Compose，推荐）

前置：Docker + Docker Compose v2；一个域名（反代 HTTPS 用）。

```bash
cd server
# 1) 首次初始化管理员（二选一）：
#    a. 编辑 docker-compose.yml，取消注释 DAYTRACE_ADMIN_USERNAME/PASSWORD 并设强密码（至少 10 位）
#    b. 或先不设，启动后用 CLI 创建（见下）
docker compose up -d --build
curl http://127.0.0.1:8787/healthz        # {"status":"ok",...}
# 2) 若用了 a：确认能登录后，立刻注释掉 compose 里的管理员密码并重启
docker compose up -d
# 3) 若用了 b：
docker compose run --rm daytrace-server create-admin --username admin
#    （交互输入密码；非交互环境用环境变量 DAYTRACE_ADMIN_PASSWORD 传入）
```

端口只绑定宿主机 `127.0.0.1:8787`，不占公网、不与已有服务冲突（若 8787 被占用，改 compose 里冒号左侧端口）。数据在独立命名卷 `daytrace-data`，容器只读文件系统、非 root、限内存 256 MiB / 0.5 CPU。

## 不用 Docker 直接跑（Python 3.12+）

```bash
cd server
DAYTRACE_DATA_DIR=./data \
DAYTRACE_ADMIN_USERNAME=admin DAYTRACE_ADMIN_PASSWORD='至少10位强密码' \
python3 daytrace_server.py serve            # 默认监听 127.0.0.1:8787
```

管理员创建后，后续启动不要再带密码环境变量。其他 CLI：

```bash
python3 daytrace_server.py create-user --username alice     # 创建普通用户
python3 daytrace_server.py --data-dir ./data check          # 完整性检查
./backup.sh ./backup.tar.gz                                 # 备份
./restore.sh ./backup.tar.gz [--force]                      # 恢复（先停服）
```

## 反向代理 HTTPS（生产必备）

本服务只提供 HTTP，**令牌与密文都必须经 HTTPS 传输**。把域名反代到 `127.0.0.1:8787`：

Caddy（自动证书）：

```caddyfile
sync.example.com {
    reverse_proxy 127.0.0.1:8787
}
```

Nginx（证书自备，如 certbot）：

```nginx
server {
    listen 443 ssl;
    server_name sync.example.com;
    ssl_certificate     /etc/letsencrypt/live/sync.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/sync.example.com/privkey.pem;
    client_max_body_size 64m;   # 与单对象上限对齐，调大上限时同步改这里
    location / {
        proxy_pass http://127.0.0.1:8787;
        proxy_set_header X-Forwarded-For $remote_addr;
        proxy_set_header X-Forwarded-Proto https;
    }
}
```

反代与本服务同机、且代理会覆写 `X-Forwarded-For` 时，可在 compose 里开启 `DAYTRACE_TRUST_PROXY=true` 让登录限流按真实 IP 计；不确定就不要开（伪造该头可绕过 IP 限流）。

Android 端填写的服务地址就是 `https://sync.example.com`。适配器默认拒绝非本机明文 HTTP 地址，除非显式允许（仅限局域网自测）。

## 配置（环境变量）

| 变量 | 默认 | 说明 |
|---|---|---|
| `DAYTRACE_DATA_DIR` | `./data`（容器内 `/data`） | 数据目录：`daytrace.db` + `objects/` |
| `DAYTRACE_HOST` / `DAYTRACE_PORT` | `127.0.0.1` / `8787` | 监听地址（容器内 `0.0.0.0`，靠 compose 回环绑定隔离） |
| `DAYTRACE_ADMIN_USERNAME` / `DAYTRACE_ADMIN_PASSWORD` | 无 | 仅首次初始化管理员；已有管理员时忽略 |
| `DAYTRACE_MAX_OBJECT_BYTES` | 64 MiB | 单对象上限，超限 413 |
| `DAYTRACE_SPACE_QUOTA_BYTES` | 10 GiB | 每空间配额，超限 507 |
| `DAYTRACE_RATE_LIMIT_PER_MINUTE` | 600 | 每令牌每分钟请求上限，超限 429 |
| `DAYTRACE_LOGIN_RATE_LIMIT_PER_MINUTE` | 20 | 每 IP+用户名登录上限 |
| `DAYTRACE_TOKEN_TTL_DAYS` | 0（不过期） | 设备令牌有效期天数；过期需重新登录，撤销随时可用 |
| `DAYTRACE_PBKDF2_ITERATIONS` | 600000 | 密码哈希迭代次数 |
| `DAYTRACE_ATTACHMENT_STORE` | `local` | 附件后端；`s3` 仅预留、未实现，设置即报错 |
| `DAYTRACE_TRUST_PROXY` | 关 | 信任 `X-Forwarded-For`（见上） |

## API 摘要

| 方法与路径 | 鉴权 | 说明 |
|---|---|---|
| `GET /healthz` | 无 | 健康检查 |
| `GET /v1/meta` | 无 | API 版本与能力声明（客户端兼容性检查） |
| `POST /v1/auth/login` | 账号密码 | `{username,password,deviceName}` → 设备令牌（只返回一次） |
| `POST /v1/auth/logout` | 令牌 | 撤销当前设备令牌 |
| `GET /v1/whoami` | 令牌 | 当前用户与空间列表 |
| `GET /v1/devices` / `DELETE /v1/devices/{id}` | 令牌 | 设备列表 / 撤销设备 |
| `POST /v1/admin/users` | 管理员令牌 | 创建用户 |
| `POST /v1/spaces` / `GET /v1/spaces` | 令牌 | 创建 / 列举自己的空间 |
| `PUT /v1/spaces/{id}/objects/{key}` | 令牌 | 条件写：`If-None-Match: *` 或 `If-Match: "<etag>"` |
| `GET/HEAD/DELETE …/objects/{key}` | 令牌 | 下载（支持 Range）/ 元信息 / 删除 |
| `GET /v1/spaces/{id}/objects?prefix=&cursor=&limit=` | 令牌 | 游标分页列举；或 `sinceSeq=` 增量列举 |

错误响应统一 `{"error":"代码","message":"说明"}`：401 令牌无效/已撤销、404 不存在或无权（不区分）、412 条件不满足、413 超大、428 缺条件头、429 限流、507 配额满。

## 备份与恢复

```bash
# Docker：备份到数据卷内，再拷出来（或直接备份整个数据卷）
docker compose exec daytrace-server python3 /app/daytrace_server.py backup --output /data/backup.tar.gz
docker compose cp daytrace-server:/data/backup.tar.gz ./backup.tar.gz
# 裸跑：
./backup.sh ./backup.tar.gz
```

备份是带 `manifest.json`（schema 版本 + 逐文件 SHA-256）的 tar.gz；SQLite 用在线快照。恢复先全量校验再落盘，篡改或损坏的备份会被拒绝；目标已有数据默认拒绝，`--force` 覆盖且把旧数据挪到 `*.pre-restore-<时间>` 旁路目录保留。**恢复前先停服**，恢复后跑一次 `check` 并登录验证。建议备份文件再同步一份到异地；它包含全部密文与账号哈希，按敏感数据保管。

## 升级

1. 先备份（见上）。
2. 拉取新代码，`docker compose up -d --build`（裸跑则替换 `daytrace_server.py` 后重启）。
3. 启动时自动执行数据迁移（schema 版本递增、单事务）；新程序拒绝打开比自己更新的 schema，降级前务必用对应版本备份恢复，不要硬降。
4. `curl /healthz` 与 `/v1/meta` 确认版本，客户端做一次同步验证。

Python 基础镜像版本固定在 `Dockerfile`（`python:3.12.7-slim-bookworm`），升级 Python 时改该行并重跑测试。

## 卸载

```bash
docker compose down            # 停容器，保留数据卷
docker compose down -v         # 连数据卷一起删（不可恢复，先备份！）
```

裸跑则停进程后删除数据目录。卸载服务端不影响手机本地日记；各设备令牌随数据删除一并失效。

## 排障

- **启动报「已有管理员，忽略 DAYTRACE_ADMIN_*」**：正常。忘了管理员密码没有找回通道：停服后用 CLI 在数据目录上新建管理员账号（`create-admin --username 新名`），或从备份恢复。
- **登录 429**：触发登录限流，等 `Retry-After` 秒数；确认反代场景下是否误开/未开 `DAYTRACE_TRUST_PROXY`。
- **客户端报令牌无效（401）**：设备被撤销、令牌过期或服务端数据被恢复到旧备份；重新登录登记设备即可，本地数据不受影响。
- **上传 413 / 507**：单对象超上限或空间配额满；调大对应环境变量（Nginx 还要同步 `client_max_body_size`）后重启。
- **PUT 412 频繁**：多设备并发推进索引的正常信号，客户端应重新拉取合并后重试；持续出现说明有设备时钟/版本异常，看客户端日志。
- **`check` 报缺本体/损坏**：多为备份恢复不完整或磁盘故障；用最近完好备份恢复，不要手工改 `objects/` 文件名（文件名是键的哈希）。
- **Docker 首次部署**：本镜像尚未在开发机实测（无 Docker 环境）。请依次确认：`docker compose build` 成功、容器以非 root 运行（`docker compose exec daytrace-server id`）、`/healthz` 正常、重启后数据仍在、备份命令可执行。发现问题先看 `docker compose logs`（日志不含令牌/密码）。

## 测试

```bash
cd server && python3 -m unittest discover -s tests -v
```

真实起 HTTP 服务覆盖：未授权、越权串读、路径遍历/恶意键、条件竞争（10 并发同键恰一成功）、超大、配额、重复提交、分页/增量、Range、设备撤销、限流、重启恢复、备份恢复与篡改拒绝、日志脱敏、无默认管理员、S3 预留不静默降级。
