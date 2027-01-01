# 阿里云部署方案（自建同步服务端）

> 状态：**方案，未部署**。本文是第七阶段的部署设计；真正上机需要所有者
> 当次授权，并先完成文末「授权前只读清单」。未授权前不连接、不修改
> 服务器，不动微信读书管家与现有 nginx/1Panel 配置。
>
> 前置条件（未满足不得部署）：独立安全审查通过、真实同步开放门禁满足
> （见 [SYNC_ARCHITECTURE.md](SYNC_ARCHITECTURE.md) 第 14 节）、
> CI 真实服务验证通过（`.github/workflows/sync-real-services.yml`）。

## 1. 现有机器基线（据既有记录，部署前须只读复核）

- 阿里云上海，Debian 13，2 核 / 1.8 GiB 内存 / 40 GB 磁盘。
- 已跑 1Panel、nginx、微信读书管家相关 Docker 容器
  （weread-reader、weread-pilot）。
- 已知问题（2026-12-30 记录，现状待复核）：certbot.service 曾 failed；
  磁盘用量曾达 72%；root 密码曾在截图中明文暴露，已提醒更换并改密钥登录。
- 机器经 Tailscale 可达；公网 SSH 现状待复核。

结论：机器资源紧（内存 1.8 GiB、磁盘已过七成），同步服务端必须按
「轻量、限额、独立、可随时停」部署，且先解决磁盘与证书两个存量问题，
否则新服务会与微信读书管家抢资源、HTTPS 也立不住。

## 2. 资源预算

| 资源 | 同步服务端预算 | 说明 |
|---|---|---|
| CPU | 0.5 核上限（compose `cpus: 0.5`） | 单进程 Python 标准库，个人量级足够 |
| 内存 | 256 MiB 上限（`mem_limit: 256m`） | 与 server/docker-compose.yml 现有设定一致 |
| 磁盘 | 数据卷独立；上线前先确认可用空间 ≥ 5 GiB | 密文对象 + SQLite；每空间配额默认 10 GiB 须按机器实际下调（见下） |
| 端口 | 仅 `127.0.0.1:8787` | 不占公网端口，不与 1Panel/nginx/weread 冲突；占用则改回环端口 |
| 带宽 | 附件走 HTTPS 反代 | 单对象上限 64 MiB，nginx `client_max_body_size` 须对齐 |

配额调整：机器磁盘 40 GB 且已用七成，默认每空间 10 GiB 配额不现实。
部署时把 `DAYTRACE_SPACE_QUOTA_BYTES` 按清理后可用空间设定
（建议先 2 GiB，扩容后再调），避免同步把磁盘写满拖垮微信读书管家。

## 3. 部署形态（Compose，独立项目）

与微信读书管家**完全隔离**：独立 Compose 项目名、独立数据卷、独立
凭据、独立反代 server 块；不共享数据库、不改 weread 的 compose、
不重启其容器。停掉同步服务不影响微信读书管家，反之亦然。

```text
/opt/daytrace-sync/            # 建议目录（部署时确认不与现有项目重名）
  docker-compose.yml           # 复制自仓库 server/docker-compose.yml 后改配额
  .env                         # 仅首次初始化管理员用，权限 600，用后删除密码行
数据卷：daytrace-data（命名卷，与 weread 卷无关）
```

部署步骤（授权后执行，逐步验证，不跳步）：

1. 只读复核（第 7 节清单）全过，确认磁盘、端口、nginx 现状。
2. 备份现有 nginx 配置与 1Panel 站点清单（只备份，不改动）。
3. 拉取仓库 `server/` 到部署目录；镜像本地构建
   `docker compose build`（基础镜像 `python:3.12.7-slim-bookworm`
   已固定版本）。构建失败即停，不降级改 Dockerfile 凑合。
4. 首次初始化管理员：用 `.env` 注入强密码（≥10 位，建议 20 位随机），
   `docker compose up -d`，确认 `/healthz` 正常后**立即删除 .env 中的
   密码并重启**（已有管理员后该变量被忽略，但密码留在文件里仍是风险）。
5. 验证：`curl http://127.0.0.1:8787/healthz`、`/v1/meta`、
   容器非 root（`docker compose exec daytrace-server id`）、
   重启容器后数据仍在、备份命令可执行（见 server/README.md 排障节）。
6. 接反代 HTTPS（第 4 节），再用合成账号做一次登录/建空间/条件写
   冒烟；真实日记同步仍须等开放门禁，不得因服务端上线就接真实数据。

## 4. 反向代理与 HTTPS

服务端只提供 HTTP，令牌与密文必须经 HTTPS。现有机器已有 nginx
（1Panel 管理），优先在 nginx 新增独立 server 块，不新装 Caddy
抢 80/443：

```nginx
server {
    listen 443 ssl;
    server_name sync.example.com;   # 换成所有者域名子域，部署前确认备案/解析
    ssl_certificate     /etc/letsencrypt/live/sync.example.com/fullchain.pem;
    ssl_certificate_key /etc/letsencrypt/live/sync.example.com/privkey.pem;
    client_max_body_size 64m;       # 与单对象上限对齐
    location / {
        proxy_pass http://127.0.0.1:8787;
        proxy_set_header X-Forwarded-For $remote_addr;
        proxy_set_header X-Forwarded-Proto https;
    }
}
```

要点与风险：

- **证书先行**：certbot.service 曾 failed，部署前先查清并修复自动续期，
  否则证书过期后客户端按设计拒绝连接（不提供忽略证书错误开关），
  同步会整体停摆。修复 certbot 属于动现有机器，须单独授权。
- **域名与备案**：大陆机房域名解析到阿里云通常涉及 ICP 备案核查；
  用哪个域名、是否已备案，部署前由所有者确认，本文不假设。
  无可用域名时备选是仅 Tailscale 内网访问（手机装 Tailscale），
  但那不是面向普通用户的形态，只作自测。
- `DAYTRACE_TRUST_PROXY=true` 仅当 nginx 同机且覆写
  `X-Forwarded-For` 时开启（上例满足）；不确定就不开。
- 安全组只放行 443（及现有必需端口）；8787 不进安全组、不绑公网。
- nginx 改动后先 `nginx -t` 再 reload，不 restart，避免波及
  微信读书管家站点；改动前备份原配置，失败立即还原。

## 5. 备份与回滚

- **备份**：服务端自带备份（manifest + 逐文件 SHA-256 的 tar.gz，
  SQLite 在线快照）。建议 cron 每日备份到独立目录，保留 7 份，
  再同步一份到异地（网盘/本地）。备份含全部密文与账号哈希，
  按敏感数据保管，权限 600。备份任务独立于微信读书管家的备份，
  不共用脚本与目录。
- **恢复演练**：上线前在 CI 已演练（sync-real-services.yml 的
  server-docker job：备份→新卷恢复→check→登录验证）；上机后用
  合成数据再演练一次，确认恢复路径在真实机器可用。
- **升级回滚**：升级前先备份；新镜像起不来或 `/healthz` 异常，
  回退到旧镜像标签并用升级前备份恢复数据卷。注意 schema 迁移是
  单向的：新程序拒绝打开更新的 schema，硬降级可能打不开库，
  因此回滚必须连数据一起回退到升级前备份，不能只换镜像。
- **整体下线**：`docker compose down` 停容器（保留卷）即可，
  手机本地日记不受影响；删卷 `down -v` 不可恢复，须所有者确认
  且已异地备份。

## 6. 不影响微信读书管家的硬约束

- 不修改、不重启 weread-reader / weread-pilot 及其卷、网络、定时任务。
- 不改 1Panel 面板配置；nginx 只新增 server 块，reload 前备份+校验。
- 资源限额（256 MiB / 0.5 CPU / 空间配额）防止同步挤占 weread 资源；
  磁盘水位纳入日常自检，超阈值先停同步保 weread。
- 部署窗口避开微信读书管家的关键任务时段；部署后观察其容器状态与
  日志一轮，确认无影响再收工。
- 两套服务的凭据、备份、日志完全分开，任一泄露不波及另一套。

## 7. 授权前只读清单（只查不改，逐项记录）

授权部署前，先只读核查并把结果报所有者确认（命令均为只读）：

- [ ] `df -h` / `free -h` / `uptime`：磁盘、内存、负载现状
- [ ] `docker ps` / `docker volume ls` / `docker stats --no-stream`：
      现有容器与资源占用（确认 weread 两容器健康）
- [ ] `ss -tlnp`：8787 及 80/443 占用情况
- [ ] `nginx -t` 与现有 server 块清单（只读查看，不 reload）
- [ ] `systemctl status certbot.service certbot.timer`：证书续期现状
- [ ] 现有域名与备案状态（所有者确认 sync 子域可用）
- [ ] SSH 登录方式复核（密钥登录是否已落实、密码登录是否关闭）
- [ ] 1Panel 版本与站点清单，确认新增站点/反代的正规入口

清单任一项异常（磁盘不足、certbot 未修复、域名未定）先处置存量问题，
再谈部署。处置存量问题同样需要所有者授权，不顺手改。

## 8. 未决事项

- 域名/备案、证书修复、磁盘清理三项前置未定，部署时间未定。
- 服务端附件 S3 后端为预留接口未实现（设置即报错），阿里云 OSS
  作附件后端不在本方案内；如需另行立项。
- 本方案未实机验证：Docker 镜像与 Compose 首次上机按
  server/README.md 排障节逐项确认，CI 通过不等于这台机器通过。
