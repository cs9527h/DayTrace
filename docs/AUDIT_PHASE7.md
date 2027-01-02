# 第七阶段审计台账（0.1.7 / versionCode 8）

基线：sync/v1，远程 0460f02。审计范围：sync 引擎/加密/密钥/索引/副本/
业务集成/草稿冲突/迁移/渠道/Keystore/调度/设置/S3/WebDAV/自建/SAF/
HTTP 支持与 server/daytrace_server.py。结论先行：**未达生产部署门禁**
（独立安全审查、双 Android 真机端到端、真实商业存储验证未完成），
同步保持实验、默认关闭。

## P0（数据丢失/密钥泄露/越权）

| 编号 | 位置 | 触发 | 影响 | 修复 | 回归 |
|---|---|---|---|---|---|
| P0-1 | SyncChannelForm/S3/WebDAV assume* | 用户勾选「声明支持」覆盖探测失败 | 无条件写存储上多设备静默覆盖 | 删除 UI 开关；已存声明忽略；适配器初始能力保守、探测结论不被 assume 覆盖；Range 降级无条件 | SyncChannelTest 网络渠道不可绕过；CI 网络用例 |
| P0-2 | SyncChannels.requireWritable | 网络渠道能力不足时单写者确认放行 | 无法约束其他设备，竞态覆盖 | 网络渠道能力不足拒绝推送（只读恢复）；仅本地目录保留指纹绑定单写者；每会话重探测，退化即暂停 | 同上 |

未发现：明文密钥入日志/备份、整库覆盖、时间戳选胜、SQLite 文件同步。
已获旧密钥设备无法远程抹除旧数据（既有边界，不夸大）；
S3/WebDAV 共享存储凭据撤销须在服务商侧完成，客户端拒绝≠凭据失效。

## P1（同步错误/静默覆盖/不一致）

| 编号 | 位置 | 问题 | 修复 |
|---|---|---|---|
| P1-1 | WebDavSyncAdapter atomicWrite | 人工声明才可能多写 | 以 MOVE 不覆盖重命名实测判定；PUT 撕裂由索引校验链检测重试 |
| P1-2 | SyncMigration | 复制期间其他设备写源渠道，切换丢增量 | 收尾源清单复核，变化中止切换、重跑幂等续传；旧渠道不删除 |
| P1-3 | 构建门禁 | experimental 档位与正式混淆 | 三档位 offline/experimental-sync/sync-release；sync-release 需显式批准变量否则 fail-closed |
| P1-4 | 服务端 | 见 server 整改（限流/超时/并发/备份一致性/S3 附件后端） | 本轮实现+真实 HTTP 测试 |
| P1-5 | 真实服务验证 | S3/WebDAV 仅 mock、Docker 未构建、双实例未验 | 新增 CI 真实服务 workflow（MinIO/WebDAV/Docker/服务端）；本地无 Docker，未在 CI 跑绿前不宣称通过 |

## P2

- 探测已用随机 UUID 前缀并 finally 清理（S3/WebDAV 既有，复核通过）。
- 能力探测每会话一次，非每对象；日常同步请求数待性能报告实测。
- HttpURLConnection WebDAV 非标准方法 Android 兼容性：须 API 26/36
  仪器实测（CI），桌面 JVM 结果不作数；未验前标记待验证。
- 大附件：分片流式加密已接入；传输层 ByteArray 接口仍有内存上限，
  GB 级实测未完成，列性能未达项。

## P3

- assume* 配置字段保留兼容但已废弃忽略，后续大版本删除。
- 文档：兼容矩阵/部署/导入/云盘可行性本轮新增，未验证项明确标注。

## 验收门禁状态

未满足：独立安全审查、双 Android 真机端到端、MinIO/WebDAV/Docker
真实 CI 结果（workflow 已写，待推送后运行）、商业存储兼容、GB 性能。
满足：P0/P1 代码整改、原签名构建路径保留、离线零请求（同步关闭）、
旧渠道数据不删除、实验说明保留。
