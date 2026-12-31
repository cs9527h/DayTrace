# 发布操作手册

仅发布项目所有者审核过的 main 提交。已生成独立的候选 Release 证书，别名为 daytrace，指纹见 SECURITY.md。保留该证书，避免重新生成。项目所有者尚需完成离线保管与恢复演练。所有候选包都要标明签名类型、包名、证书指纹和构建提交。

## 签名密钥和可恢复性

1. 所有者离线核验现有 PKCS12 和证书。运行 `keytool -list -v -keystore release.p12 -alias daytrace`，在提示时输入密码。任何指纹不符都应停止发布。没有私钥时应找回备份。
2. 至少两份独立的离线加密备份，分开保管密钥文件和密码。记录密钥别名、证书 SHA-256、创建日期、保管人和恢复流程。用第二份副本测试签名与证书一致性。只在公开记录中列出证书指纹。GitHub Secrets 不能替代离线备份。
3. 在 GitHub 的 Environments 建立 `production` 与 `publication`，各自限制为受保护的 main 分支，启用必需审核者。推荐设置禁止自审且限制管理员绕过。禁止外部 PR 获取这些权限。限制主分支写权限，重点审核工作流、签名脚本和构建依赖。未配置审核人或无法验证保护规则时停止发布。
4. 在 `production` 环境添加 Secrets `KEYSTORE_B64`（无换行的 Base64 密钥库）、`KEY_ALIAS`、`KS_PASSWORD`、`KEY_PASSWORD`。用密码管理器或安全的标准输入导入。环境变量 `CERT_SHA256` 填写离线证书指纹，移除冒号后为 64 位十六进制。Base64 不提供保密性。不要把凭据放进仓库、聊天、工单或 Actions 输出。
5. 保持包名 `io.daytrace.app` 和证书不变，后续版本递增 versionCode，逐项同步 Gradle、签名检查、工作流、安装测试和版本文档。密钥丢失后，普通侧载安装无法用另一把钥匙覆盖升级。先暂停发版并恢复备份。不要建议用户卸载唯一一份本地日记。

## 审核与执行

- 用 JDK 17、Android SDK 36 复核构建。执行 `./gradlew -I scripts/inventory.gradle :app:inventory :app:testDebugUnitTest :app:lint :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest`。在无私人数据的 API 26 和 API 36 模拟器分别执行 `./gradlew :app:connectedDebugAndroidTest`。
- 运行 `python3 scripts/audit.py`。它读取 Gradle 已选取的 releaseRuntimeClasspath 版本及其 POM，把公开 Maven 坐标发送给 OSV 批量查询接口，结果写入 `app/build/reports/dependencies/`。网络错误、未知许可证和匹配的安全公告会阻止通过。检查传递依赖的 NOTICE、许可证原文和生成报告。OSV 仅能覆盖公开收录的风险，构建工具、测试依赖和代码审计仍需单独复核。
- 检查上一版真实备份和新版本往返测试（私下使用合成数据），核对数据库迁移、附件散列和异常恢复。检查权限、日志、隐私说明、键盘、图片、长列表和界面，核实 Android 8.0 以及 arm64-v8a 与 x86_64 的实测结果。留存证据到 TEST_REPORT 和 PROJECT_STATUS，更新 README、CHANGELOG 及 RELEASE_NOTES。功能或安全门禁有缺口时到此为止。
- 从 GitHub Actions 的 Prepare DayTrace draft 选择 main，手动输入 `v0.1.0`。自动重跑编译、JVM、Lint、依赖审计及两个 API 的 Android 测试。审核工作流提交、日志与报告再批准 production。签名任务只处理来自该次运行的 R8 APK。脚本校验对齐、签名、证书、包名、版本、SDK、体积和校验和。
- 两个模拟器分别安装签名包、启动和同版本重装。该步骤不能替代跨版本升级测试。下载本次 signed-candidate 并按下方命令验证，在独立 arm64 设备上实测。后续更新必须使用上一正式版创建数据后再覆盖安装，复核解锁、图片、查询和备份。存在任何阻塞均拒绝 publication。
- 确认所有门禁通过再批准 publication。工作流核对 main 未移动和目标标签不存在，创建草稿，下载并逐字节比较资产，再次核验仍为草稿后停止。必须另行取得项目所有者最终确认才可手动正式发布。失败时检查残留草稿和标签，核对状态，不得覆盖或重用已发布标签。发布后重新下载并核对资产、证书和状态，记录 Release 链接及提交。

## 验证下载

在包含两个正式资产的目录，使用可信渠道公布的 APK 散列和签名证书指纹逐一核对。

```sh
sha256sum --check SHA256SUMS.txt
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs DayTrace-v0.1.0.apk
```

只在核对通过后手动确认安装。签名不匹配时停止操作，保留现有数据。

也可在源码根目录运行 `scripts/verify-apk.sh /path/to/DayTrace-v0.1.0.apk`。同时检查证书固定指纹、v2、16 KiB ZIP 对齐、核心权限、ABI、包名、版本信息、APK 完整性与体积。此脚本依赖 Build Tools 36.0.0、GNU coreutils 和 Python 3。校验摘要须另外通过可信渠道获得。

## 能力档位（离线候选与实验同步）

`scripts/check-unsigned.sh <apk> [profile]` 按能力档位检查未签名包的权限，档位未知或声明文件格式错误时直接失败，不自动放宽：

- `offline`：离线候选门禁。禁止 `INTERNET`、`ACCESS_NETWORK_STATE` 及相机、定位、媒体读取等敏感能力。正式版与离线候选必须显式使用此档位；`scripts/sign.sh` 与 `scripts/verify-apk.sh` 始终是离线门禁，不受档位影响。
- `experimental-sync`：仅供所有者已授权联网的实验同步构建（如 0.1.6）。只允许恰好各声明一次 `INTERNET` 与 `ACCESS_NETWORK_STATE`（未开启同步时零网络请求、无默认服务器），其余敏感能力与 debuggable 仍全部禁止；少声明或重复声明同样失败。

未传档位时读取已提交的声明文件 `scripts/build-capability-profile`，文件不存在则默认 `offline`。该声明只存在于实验分支；合并回离线候选或准备正式发布前，必须删除声明文件（或改回 `offline`）、移除联网权限，并以 `offline` 档位复核，不得把实验档位带入正式发布。

## v0.1.0-rc.1 试用包的边界

候选标识仅用于区分制品，不改变包内版本。核对公共提交的 Android verification、R8 归档摘要和内部版本控制元数据，在签名隔离区签署，逐项比对签名前后 APK 内容及证书，再在隔离设备覆盖，回读安装文件。候选草稿只供维护者复核。草稿创建后重新下载每个附件逐字节比对。未核实独立备份恢复与发布保护前不公开，未获稳定版授权不操作 v0.1.0。遇到失败先核对已有草稿，不重建目标或覆盖附件。

### 离线签名交接

Signed candidate acceptance 限定所有者在 main 主动运行。它仅有只读仓库和 Actions 访问权限，不创建标签、修改 Release 或访问签名凭据。对本次候选，下载源运行 52546601700 的 release-unsigned 并验证归档与 APK 摘要。使用已在隔离环境签署、验证和设备回读的候选文件执行下列命令。

```bash
zstd -16 --patch-from=app-release-unsigned.apk DayTrace-v0.1.0.apk -o candidate.zst
base64 -w0 candidate.zst > transport.txt
gh workflow run candidate.yml --ref main -F transport=@transport.txt
```

输入仅为两个 APK 间公开字节的压缩差异，不能传入密钥库、口令、凭据或用户文件。不得提交传输文件。输入内容可通过制品取得，按公开数据处理。脚本在解压前检查两个输入的固定 SHA-256，随后验证完整 APK 摘要、项目证书、ABI 和包清单。只有安装、连续记录、同签重装与数据复核均成功才上传签名候选测试制品。Actions 制品有保留期，不能代替 Release。若源制品到期，用独立保留的已核验 APK 进行后续验收，不接受其他构建自动替换。

此任务只服务于当前 rc.1。后续版本重新审定源提交、制品、哈希和审批流程。若 zstd 版本导致压缩输出不同，请保留原交接文件，不放宽校验。
