# 拾光日记 DayTrace 自建同步服务端

轻量单进程同步服务：**仅 Python 标准库**（无第三方依赖），SQLite 存元数据，对象本体（客户端加密后的**密文**）存本地磁盘或 S3 兼容对象存储。服务端不解密、不解析日记正文；对象键是随机 ID 与密钥化标识，不含正文信息。

> 验证状态（如实标注）：服务端已在本机用 Python 3.12 直接运行并通过 `server/tests/` 全部真实 HTTP 测试（含本地假 S3 的 SigV4 验签联调）；**真实云厂商 S3、Docker 镜像与 Compose 尚未实机验证**（开发机无 Docker/云凭据），首次部署请按本文「排障」逐项确认。

## 功能一览

- 管理员初始化：环境变量/密钥文件（`*_FILE`，如 Docker secrets）或 CLI 显式创建，**无默认账号/密码**；已有管理员后环境变量被忽略，不会重置密码。
- 用户认证：密码 PBKDF2-HMAC-SHA256 + 随机盐；每台设备独立令牌，库内只存令牌 SHA-256 哈希，可逐设备撤销，**默认 90 天过期**；改密码撤销其他设备，管理员可禁用账号、重置密码（均撤销相关令牌）。
- 空间隔离：令牌所属用户不是成员时一律 404，不泄露存在性；管理员也不能读他人空间。
- 不可变对象：`PUT` 必须带条件头——`If-None-Match: *`（putIfAbsent）或 `If-Match: "<etag>"`（条件提交，并发改动 412）；无条件覆盖 428。本体按内容寻址（etag）存储，先写本体校验、再事务提交元数据，崩溃只留孤儿本体由巡检/GC 清理。
- 分页列举增量：按键字典序游标分页（`prefix/cursor/limit`），另支持 `sinceSeq` 按写入序号增量拉取；下载支持 `Range` 与 `If-None-Match` 304。
- 附件后端二选一、**失败不回退**：`local` 本地磁盘，或 `s3`（标准库 SigV4，bucket/prefix 可配，上传读回校验、读取校验摘要、删除后确认）。S3 配置不全/不可达/凭据错误时拒绝启动，请求期失败返回 502，绝不静默改用本地盘。本地与 S3 之间有迁移命令。
- 防护：登录多维限流（IP/用户名/IP+用户名/全局，只计失败）、API 按令牌+IP 限流、请求大小/头/路径/JSON 上限、并发与传输并发上限、慢连接超时、单对象/空间配额/数量上限、磁盘余量预检、对象键白名单（键原文永不进文件系统/S3 路径）、日志脱敏（不记 IP/路径/用户名/令牌/密码）。
- 健康检查 `GET /healthz`（存活）、`GET /readyz`（DB+后端就绪）、能力协商 `GET /v1/meta`、数据迁移版本（SQLite `user_version`，迁移前自动留备份，拒绝旧程序开新 schema）、备份/恢复/巡检/迁移 CLI。

## 快速开始（Docker Compose，推荐）

前置：Docker + Docker Compose v2；一个域名（反代 HTTPS 用）。

```bash
cd server
# 1) 首次初始化管理员（三选一）：
#    a. 密钥文件：mkdir secrets && printf '%s' '至少10位强密码' > secrets/admin_password.txt
#       然后取消 compose 里 secrets 与 DAYTRACE_ADMIN_* 两处注释
#    b. 临时明文环境变量（启动成功后立刻删除并重启）
#    c. 先不设，启动后用 CLI 创建（见下）
docker compose up -d --build
curl http://127.0.0.1:8787/healthz        # {"status":"ok",...}
# 2) 若用了 b：确认能登录后，立刻删掉 compose 里的管理员密码并重启
docker compose up -d
# 3) 若用了 c：
docker compose run --rm daytrace-server create-admin --username admin
```

端口只绑定宿主机 `127.0.0.1:8787`。数据在独立命名卷 `daytrace-data`；容器非 root（10001）、只读根文件系统、限内存 256 MiB / 0.5 CPU / 128 PID，日志轮转 10 MiB×3。注意：改用宿主机目录绑定挂载时，需先把目录属主改成 10001（`chown -R 10001:10001 ./data`），否则容器写不了。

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
python3 daytrace_server.py --data-dir ./data check          # 完整性巡检
python3 daytrace_server.py --data-dir ./data patrol --delete-orphans
./backup.sh ./backup.tar.gz                                 # 备份
./restore.sh ./backup.tar.gz [--force]                      # 恢复（先停服）
```

同一数据目录只允许一个服务实例（文件锁）；恢复/迁移与运行中服务互斥，备份/巡检可与服务并发。

## S3 附件后端

```bash
DAYTRACE_ATTACHMENT_STORE=s3 \
DAYTRACE_S3_ENDPOINT=https://s3.us-east-1.amazonaws.com \
DAYTRACE_S3_BUCKET=your-bucket \
DAYTRACE_S3_REGION=us-east-1 \
DAYTRACE_S3_PREFIX=daytrace \
DAYTRACE_S3_ACCESS_KEY_FILE=/run/secrets/s3_access_key \
DAYTRACE_S3_SECRET_KEY_FILE=/run/secrets/s3_secret_key \
python3 daytrace_server.py serve
```

- 对象键为 `<prefix>/<spaceId>/<etag>`，只存密文；SQLite 元数据仍在数据目录，**备份必须同时覆盖 DB 与 S3 本体**（见下，备份命令会自动把 S3 本体下载入档）。
- endpoint 必须 https；仅回环地址或显式 `DAYTRACE_S3_ALLOW_INSECURE_HTTP=true`（内网 MinIO）才允许 http。寻址风格 `DAYTRACE_S3_ADDRESSING_STYLE=auto|path|virtual`（AWS 默认 virtual，自定义 endpoint 默认 path）。自签 CA 用 `DAYTRACE_S3_CA_FILE`。临时凭据用 `DAYTRACE_S3_SESSION_TOKEN(_FILE)`。
- 凭据所需权限：该 prefix 下 `PutObject/GetObject/DeleteObject`（含 Head）与 `ListBucket`（启动探活与巡检）。建议用只限该 bucket/prefix 的最小权限子账号。
- 从本地迁移到 S3（先停服，配好 S3 环境变量后）：

```bash
python3 daytrace_server.py migrate-attachments --from local --to s3 --dry-run
python3 daytrace_server.py migrate-attachments --from local --to s3
# 校验无误后改 DAYTRACE_ATTACHMENT_STORE=s3 重启，再跑 check 巡检；
# 确认无误后可加 --delete-source 删本地本体（或保留作冷备）。
```

反向迁移 `--from s3 --to local` 同理。迁移逐个校验摘要、幂等可重跑，任一失败中止且不删源。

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

让登录限流按真实 IP 计：设置 `DAYTRACE_TRUSTED_PROXIES=127.0.0.0/8,::1/128`（填代理直连本服务时的来源网段）。**只有直连对端在可信网段内才采信 `X-Forwarded-For`**，且从链右端跳过可信代理取第一个不可信地址，客户端伪造的链左端条目无效。不填则一律不采信（限流按代理 IP 计，多用户共享额度）。旧开关 `DAYTRACE_TRUST_PROXY=true` 等价于仅信任回环代理。

Android 端填写的服务地址就是 `https://sync.example.com`。适配器默认拒绝非本机明文 HTTP 地址，除非显式允许（仅限局域网自测）。

## 配置（环境变量）

| 变量 | 默认 | 说明 |
|---|---|---|
| `DAYTRACE_DATA_DIR` | `./data`（容器内 `/data`） | 数据目录：`daytrace.db` + 本地后端时 `objects/` |
| `DAYTRACE_HOST` / `DAYTRACE_PORT` | `127.0.0.1` / `8787` | 监听地址（容器内 `0.0.0.0`，靠 compose 回环绑定隔离） |
| `DAYTRACE_ADMIN_USERNAME` / `DAYTRACE_ADMIN_PASSWORD(_FILE)` | 无 | 仅首次初始化管理员；已有管理员时忽略 |
| `DAYTRACE_MAX_OBJECT_BYTES` | 64 MiB | 单对象上限（硬上限 256 MiB），超限 413 |
| `DAYTRACE_SPACE_QUOTA_BYTES` | 10 GiB | 每空间配额，超限 507 |
| `DAYTRACE_RATE_LIMIT_PER_MINUTE` | 600 | 每令牌每分钟请求上限，超限 429 |
| `DAYTRACE_LOGIN_RATE_LIMIT_PER_MINUTE` | 20 | 每 IP+用户名登录失败上限（另有 IP 60/用户名 30/全局 300 三个维度，变量名加 `IP_`/`USER_`/`GLOBAL_`） |
| `DAYTRACE_TOKEN_TTL_DAYS` | 90 | 设备令牌有效期天数（0=不过期）；过期需重新登录 |
| `DAYTRACE_PBKDF2_ITERATIONS` | 600000 | 密码哈希迭代次数（下限 100000） |
| `DAYTRACE_ATTACHMENT_STORE` | `local` | 附件后端 `local` 或 `s3`，失败不回退 |
| `DAYTRACE_S3_ENDPOINT/BUCKET/REGION/PREFIX` | AWS / 无 / `us-east-1` / `daytrace` | S3 后端参数 |
| `DAYTRACE_S3_ACCESS_KEY(_FILE)` / `DAYTRACE_S3_SECRET_KEY(_FILE)` | 无 | S3 凭据，只经环境/密钥文件注入 |
| `DAYTRACE_TRUSTED_PROXIES` | 空 | 可信代理 CIDR 列表，XFF 采信依据 |
| `DAYTRACE_MAX_CONCURRENT_REQUESTS` / `_TRANSFERS` | 32 / 8 | 并发与大对象传输并发上限，超限 503 |
| `DAYTRACE_REQUEST_TIMEOUT_SECONDS` / `DAYTRACE_BODY_TIMEOUT_SECONDS` | 15 / 180 | 慢连接空闲超时 / 请求体总时长上限 |
| `DAYTRACE_MAX_SPACES_PER_USER` / `_DEVICES_PER_USER` / `_OBJECTS_PER_SPACE` / `DAYTRACE_MAX_USERS` | 20 / 20 / 100000 / 1000 | 数量上限，超限 507 |
| `DAYTRACE_MIN_FREE_BYTES` | 64 MiB | 本地后端磁盘余量预检，低于则写入 507 |
| `DAYTRACE_ORPHAN_GRACE_SECONDS` | 3600 | 孤儿本体 GC 宽限期 |

## API 摘要

| 方法与路径 | 鉴权 | 说明 |
|---|---|---|
| `GET /healthz` / `GET /readyz` | 无 | 存活 / 就绪（DB+后端） |
| `GET /v1/meta` | 无 | API 版本与能力声明（不含 bucket/endpoint） |
| `POST /v1/auth/login` | 账号密码 | `{username,password,deviceName}` → 设备令牌（只返回一次） |
| `POST /v1/auth/logout` | 令牌 | 撤销当前设备令牌 |
| `POST /v1/auth/password` | 令牌 | 改密码（撤销其他设备） |
| `GET /v1/whoami` | 令牌 | 当前用户与空间列表 |
| `GET /v1/devices` / `DELETE /v1/devices/{id}` | 令牌 | 设备列表 / 撤销设备 |
| `GET/POST /v1/admin/users` | 管理员令牌 | 用户列表 / 创建用户 |
| `POST /v1/admin/users/{name}/disable\|enable\|reset-password` | 管理员令牌 | 禁用/启用/重置密码 |
| `POST /v1/spaces` / `GET /v1/spaces` | 令牌 | 创建 / 列举自己的空间 |
| `PUT /v1/spaces/{id}/objects/{key}` | 令牌 | 条件写：`If-None-Match: *` 或 `If-Match: "<etag>"` |
| `GET/HEAD/DELETE …/objects/{key}` | 令牌 | 下载（Range/304）/ 元信息 / 删除 |
| `GET /v1/spaces/{id}/objects?prefix=&cursor=&limit=` | 令牌 | 游标分页列举；或 `sinceSeq=` 增量列举 |

错误响应统一 `{"error":"代码","message":"说明"}`：401 令牌无效/已撤销/过期、404 不存在或无权（不区分）、412 条件不满足、413 超大、428 缺条件头、429 限流、502 本体后端故障/损坏、503 并发超限、507 配额/磁盘/数量上限。

## 备份、巡检与恢复

```bash
# Docker：备份到数据卷内，再拷出来
docker compose exec daytrace-server python3 /app/daytrace_server.py backup --output /data/backup.tar.gz
docker compose cp daytrace-server:/data/backup.tar.gz ./backup.tar.gz
# 裸跑（S3 后端时带上同样的 S3 环境变量，本体自动下载入档）：
./backup.sh ./backup.tar.gz
python3 daytrace_server.py check     # 逐对象校验本体 + 孤儿报告
python3 daytrace_server.py patrol --delete-orphans   # 清理孤儿本体
```

备份格式 v2：带 `manifest.json`（schema 版本 + 逐文件 SHA-256）的 tar.gz，含 SQLite 在线快照与全部密文本体（无论本体在本地还是 S3），可跨后端恢复；旧版 v1 备份仍可恢复。备份先快照再按引用逐个校验本体入档，并发删除导致缺失会自动重做快照，仍缺失则明确失败、不产出残档；输出先写临时档 fsync 后原子替换。

恢复先全量校验（成员白名单/数量/总大小上限防解压炸弹、逐文件哈希、DB 完整性、引用闭合）再落盘；目标为 S3 时先上传校验本体再换 DB，失败目标不动。目标已有数据默认拒绝，`--force` 覆盖且把旧数据挪到 `*.pre-restore-<时间>` 旁路目录保留。**恢复前先停服**（文件锁会拒绝与运行中服务并发恢复），恢复后跑一次 `check` 并登录验证。备份文件含全部密文与账号哈希，按敏感数据保管并异地留一份。

## 升级

1. 先备份（见上）。
2. 拉取新代码，`docker compose up -d --build`（裸跑则替换 `daytrace_server.py` 后重启）。
3. 启动时自动执行数据迁移（schema 版本递增、单事务、迁移前留 `daytrace.db.pre-migration-v<N>-<时间>` 备份）；新程序拒绝打开比自己更新的 schema，降级前务必用对应版本备份恢复，不要硬降。
4. `curl /healthz`、`/readyz` 与 `/v1/meta` 确认版本，客户端做一次同步验证。

Python 基础镜像版本固定在 `Dockerfile`（`python:3.12.7-slim-bookworm`），升级 Python 时改该行并重跑测试。

## 卸载

```bash
docker compose down            # 停容器，保留数据卷
docker compose down -v         # 连数据卷一起删（不可恢复，先备份！）
```

S3 后端另需自行删除 bucket 内 prefix 下本体。卸载服务端不影响手机本地日记；各设备令牌随数据删除一并失效。

## 排障

- **启动报「已有管理员，忽略 DAYTRACE_ADMIN_*」**：正常。忘了管理员密码没有找回通道：停服后用 CLI 在数据目录上新建管理员账号（`create-admin --username 新名`），或从备份恢复。
- **启动报 S3 探活失败**：查 endpoint/bucket/region/凭据权限（需 ListBucket）；服务端不会回退本地盘，先修 S3 再启动。明文 http endpoint 仅回环或显式开启 `DAYTRACE_S3_ALLOW_INSECURE_HTTP`。
- **登录 429**：触发登录限流（只计失败），等 `Retry-After` 秒数；确认 `DAYTRACE_TRUSTED_PROXIES` 是否与代理拓扑一致。
- **客户端报令牌无效（401）**：设备被撤销、令牌过期（默认 90 天）、账号被禁用或服务端数据被恢复到旧备份；重新登录登记设备即可，本地数据不受影响。
- **上传 413 / 507**：单对象超上限、空间配额满、数量上限或磁盘余量不足；调大对应环境变量（Nginx 还要同步 `client_max_body_size`）后重启。
- **PUT 412 频繁**：多设备并发推进索引的正常信号，客户端应重新拉取合并后重试；持续出现说明有设备时钟/版本异常，看客户端日志。
- **502 store_missing/store_corrupt**：元数据与本体不一致或后端故障；跑 `check` 定位，用最近完好备份恢复，不要手工改 `objects/` 文件名（文件名是内容 etag）或 S3 对象键。
- **Docker 首次部署**：本镜像尚未在开发机实测（无 Docker 环境）。请依次确认：`docker compose build` 成功、容器以非 root 运行（`docker compose exec daytrace-server id`）、`/healthz` 与 `/readyz` 正常、重启后数据仍在、备份命令可执行。发现问题先看 `docker compose logs`（日志不含令牌/密码/IP）。

## 测试

```bash
cd server && python3 -m unittest discover -s tests -v
```

真实起 HTTP 服务覆盖：未授权、越权串读、管理员无空间旁路、路径遍历/恶意键、HTTP 畸形请求（重复头/重复 JSON 键/类型混淆）、条件竞争、超大、配额、分页/增量、Range/304、设备撤销/过期、改密码/禁用/重置、多维登录限流与可信代理 XFF、并发上限 503、慢连接断开、磁盘满 507、本体损坏 502、旧布局迁移、孤儿 GC、重启恢复、备份 v1/v2 与篡改/tar 攻击拒绝、日志脱敏、无默认管理员、S3 全流程（假 S3 独立验签）、S3 故障不回退、本地↔S3 迁移、S3 备份恢复。
