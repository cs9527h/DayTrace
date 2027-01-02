# 兼容矩阵（同步渠道与验证状态）

> 原则：没实测就写未验证。mock 通过、协议脚本写好、CI 配置就绪，
> 都不等于真实服务兼容。本文随 CI 首次真实运行结果更新；
> 更新时附运行链接与日期，不凭印象改状态。
>
> 状态图例：✅ 已实测通过（附证据） · 🟡 部分验证 · ❌ 未验证 ·
> ⛔ 不支持/不做。截至第七阶段 C 交付时，真实服务 CI 尚未推送运行，
> 因此下表无 ✅（本地 mock 与单元测试不计入真实兼容）。

## 1. 渠道矩阵

| 渠道 | 实现 | 验证程度 | 条件写 | 列举一致性 | Range | 备注 |
|---|---|---|---|---|---|---|
| 本地目录（SAF） | 已实现 | 🟡 JVM 契约测试；双真机未验 | 无真条件写，单写者降级 | 本地文件系统 | 不适用 | 多写者靠冲突检测暂停，不防冲突 |
| 自建服务端 | 已实现（server/ + 适配器） | 🟡 Python 真实 HTTP 测试（本地进程）；Docker 镜像 CI 待跑 | If-None-Match / If-Match 真条件写 | 游标分页 + sinceSeq | 支持 | 公网部署/反代 TLS 未做，见 DEPLOY_ALIYUN.md |
| S3（MinIO 系 Silo） | 适配器已实现 | ❌ CI 脚本就绪待首跑 | 待实测 | 待实测 | 待实测 | 上游 MinIO 镜像已下架，CI 用分叉 Silo 固定版；上游本体手动 job 源码构建 |
| S3（上游 MinIO 本体） | 同上 | ❌ 手动 job 待跑 | 待实测 | 待实测 | 待实测 | 社区版仓库已归档、镜像下架，长期可用性存疑 |
| AWS S3 | 同上 | ❌ 未验证 | 未知 | 未知 | 未知 | 需真实账号跑 probeCapabilities + 契约 |
| Cloudflare R2 | 同上 | ❌ 未验证 | 未知 | 未知 | 未知 | 同上；注意 R2 条件写与 ETag 语义差异待实测 |
| 阿里云 OSS | 同上 | ❌ 未验证 | 未知 | 未知 | 未知 | 同上；OSS 的 S3 兼容层差异待实测 |
| WebDAV（Apache mod_dav） | 适配器已实现 | ❌ CI 脚本就绪待首跑 | 待实测 | 待实测 | 待实测 | CI 靶机 httpd:2.4.62 + tools/ci-webdav-httpd.conf（显式 DavLockDB）；mod_dav 弱 ETag 期间立即 If-Match CAS 不可用，条件写记 false 拒绝多写；死属性存 SHA 单独探测 |
| WebDAV（Nextcloud） | 同上 | ❌ 未验证 | 未知 | 未知 | 未知 | 需自建 Nextcloud 实例实测；应用密码流程待验 |
| WebDAV（坚果云） | 同上 | ❌ 未验证 | 未知 | 未知 | 未知 | 需真实账号；流量配额与条件写支持待实测 |
| OneDrive（Graph AppFolder） | 适配器已实现（OAuth PKCE + 向导） | ❌ 未验证（仅假 Graph 传输层单测） | 待实测（探针决定，含上传会话交错） | 待实测 | 待实测 | 需真实 Microsoft 账号跑 probeCapabilities + 契约；见 CLOUD_CHANNELS.md 第 2 节 |
| Google Drive / Dropbox | 未实现 | ⛔ 未启动 | — | — | — | 可行性见 CLOUD_CHANNELS.md |
| 百度网盘 / 115 | 未实现 | ⛔ 仅研究 | — | — | — | 官方路径与准入见 CLOUD_CHANNELS.md；禁止逆向私人接口 |

## 2. Android 版本矩阵

| 环境 | 覆盖 | 状态 |
|---|---|---|
| API 26 模拟器（checks.yml device job） | 仪器 UI/存储测试 | 🟡 既有 CI；同步双实例待 DualDeviceSyncInstrumentedTest |
| API 36 模拟器（checks.yml device job） | 同上 | 🟡 同上 |
| API 26 + API 36 双实例对自建服务器 | push → pull-edit → verify 三阶段 | ❌ 仪器测试类不存在，CI 记关键跳过判失败 |
| 真机（arm64）双机 | 全部同步场景 | ❌ 未验证 |
| Robolectric / JVM 单元测试 | 引擎、加密、适配器 mock 契约 | 🟡 本地与既有 CI |

## 3. 双实例仪器测试契约（app 侧待实现）

CI（sync-real-services.yml 的 android-dual job）按以下契约调用，
app 侧实现时以此为准；契约变更须同步改 workflow 与本文。

- 类名：`io.daytrace.app.DualDeviceSyncInstrumentedTest`
  （`app/src/androidTest/java/io/daytrace/app/`）。
- instrumentation 参数：
  - `daytrace.phase`：`push` | `pull-edit` | `verify`
  - `daytrace.serverUrl`：如 `http://10.0.2.2:8787`
    （模拟器访问宿主机；明文仅限此 CI 场景，适配器须显式自测开关）
  - `daytrace.username` / `daytrace.password`：CI 一次性账号
- 阶段语义（全部合成数据，固定种子内容便于断言）：
  - `push`（API 26）：新建同步空间，写入固定合成日记若干条（含一张
    合成图片附件），同步成功后把空间标识与恢复材料经服务端可见的
    确定性位置传递（如固定空间名查找），不依赖跨模拟器文件共享。
  - `pull-edit`（API 36）：以同一账号加入同一空间，拉取并断言内容
    一致；再编辑其中一条、新增一条，同步推送。
  - `verify`（API 26）：拉取并断言 B 的编辑与新增已收敛，
    记录数与图片哈希对账一致。
- 断言失败即测试失败；网络不可达不得 Assume 跳过（CI 环境内
  服务端必达，跳过视为关键跳过判失败）。
- 三阶段各跑一次 connectedDebugAndroidTest；每阶段模拟器为全新
  安装，本地状态不跨阶段保留，收敛只能靠服务端——这是设计意图。

## 4. 能力探测与降级规则（与架构一致）

- 适配器 `probeCapabilities()` 实测结果决定多设备写入放行；
  探测或显式声明不满足时单写者降级或拒绝，不静默降级。
- CI 协议测试中的 `capability_*` 用例不支持时记跳过并写入能力
  JSON（如 WebDAV 死属性），不判 CI 失败；但该能力对应的适配器
  行为（如 SHA 死属性校验）必须有降级路径并在界面如实说明，
  否则该渠道不得开放多设备同步。
- 关键用例（条件写不覆盖、CAS、分页、multipart、登录建空间）
  跳过或缺失时 CI 汇总判失败（tools/ci_test_summary.py）。

## 5. 更新规则

- 每次 CI 真实运行后，把对应行状态、服务版本、运行链接、日期
  填入本表；失败如实记失败与原因，不删行。
- 服务商实现（AWS/R2/OSS/坚果云）验证须用真实账号跑
  probeCapabilities + 契约套件，记录能力基线后才改状态。
- 镜像版本变更（Silo/httpd）须重跑 CI 并更新本表版本号。
