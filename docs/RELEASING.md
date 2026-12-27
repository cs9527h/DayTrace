# 发布操作手册

仅发布项目所有者审核过的 main 提交。初始化阶段没有正式证书，也不应把测试证书登记成升级证书。所有候选包都要标明签名类型、包名、证书指纹和构建提交。

## 签名密钥和可恢复性

1. 所有者在离线可信设备上检查是否已有本项目的正式证书。仅首次且没有已有正式证书时创建独立的 DayTrace 密钥。以下命令会提示输入密码。请选用密码管理器生成的高强度随机密码，避免命令行参数或 shell 历史记录出现密码。使用 PKCS12 时密钥密码与库密码相同。
   ```sh
   umask 077
   keytool -genkeypair -storetype PKCS12 -keystore DayTrace-release.p12 \
     -alias daytrace-release -keyalg RSA -keysize 4096 -validity 20000 \
     -dname "CN=DayTrace Release"
   keytool -list -v -keystore DayTrace-release.p12 -alias daytrace-release
   ```
2. 至少两份独立的离线加密备份，分开保管密钥文件和密码。记录密钥别名、证书 SHA-256、创建日期、保管人和恢复流程。用第二份副本测试签名与证书一致性。只在公开记录中列出证书指纹。GitHub Secrets 不能替代离线备份。
3. 在 GitHub 的 Environments 建立 `production` 与 `publication`，各自限制为受保护的 main 分支，启用必需审核者。推荐设置禁止自审且限制管理员绕过。禁止外部 PR 获取这些权限。限制主分支写权限，重点审核工作流、签名脚本和构建依赖。未配置审核人或无法验证保护规则时停止发布。
4. 在 `production` 环境添加 Secrets `KEYSTORE_B64`（无换行的 Base64 密钥库）、`KEY_ALIAS`、`KS_PASSWORD`、`KEY_PASSWORD`。用密码管理器或安全的标准输入导入。环境变量 `CERT_SHA256` 填写离线证书指纹，移除冒号后为 64 位十六进制。Base64 不提供保密性。不要把凭据放进仓库、聊天、工单或 Actions 输出。
5. 保持包名 `io.daytrace.app` 和证书不变，后续版本递增 versionCode，逐项同步 Gradle、签名检查、工作流、安装测试和版本文档。密钥丢失后，普通侧载安装无法用另一把钥匙覆盖升级。先暂停发版并恢复备份。不要建议用户卸载唯一一份本地日记。

## 审核与执行

- 用 JDK 17、Android SDK 36 复核构建。执行 `./gradlew -I scripts/inventory.gradle :app:inventory :app:testDebugUnitTest :app:lint :app:assembleDebug :app:assembleRelease :app:assembleDebugAndroidTest`。在无私人数据的 API 26 和 API 36 模拟器分别执行 `./gradlew :app:connectedDebugAndroidTest`。
- 运行 `python3 scripts/audit.py`。它读取 Gradle 已选取的 releaseRuntimeClasspath 版本及其 POM，把公开 Maven 坐标发送给 OSV 批量查询接口，结果写入 `app/build/reports/dependencies/`。网络错误、未知许可证和匹配的安全公告会阻止通过。检查传递依赖的 NOTICE、许可证原文和生成报告。OSV 仅能覆盖公开收录的风险，构建工具、测试依赖和代码审计仍需单独复核。
- 检查上一版真实备份和新版本往返测试（私下使用合成数据），核对数据库迁移、附件散列和异常恢复。检查权限、日志、隐私说明、键盘、图片、长列表和界面，核实 Android 8.0 以及 arm64-v8a 与 x86_64 的实测结果。留存证据到 TEST_REPORT 和 PROJECT_STATUS，更新 README、CHANGELOG 及 RELEASE_NOTES。功能或安全门禁有缺口时到此为止。
- 从 GitHub Actions 的 Publish DayTrace 选择 main，手动输入 `v0.1.0`。自动重跑编译、JVM、Lint、依赖审计及两个 API 的 Android 测试。审核工作流提交、日志与报告再批准 production。签名任务只处理来自该次运行的 R8 APK。脚本校验对齐、签名、证书、包名、版本、SDK、体积和校验和。
- 两个模拟器分别安装签名包、启动和同版本重装。该步骤不能替代跨版本升级测试。下载本次 signed-candidate 并按下方命令验证，在独立 arm64 设备上实测。后续更新必须使用上一正式版创建数据后再覆盖安装，复核解锁、图片、查询和备份。存在任何阻塞均拒绝 publication。
- 确认所有门禁通过再批准 publication。工作流核对 main 未移动和目标标签不存在，创建草稿，下载并逐字节比较资产，最后转为公开正式版。失败时检查残留草稿和标签，核对状态，不得覆盖或重用已发布标签。发布后重新下载并核对资产、证书和状态，记录 Release 链接及提交。

## 验证下载

在包含两个正式资产的目录，使用可信渠道公布的 APK 散列和签名证书指纹逐一核对。

```sh
sha256sum --check SHA256SUMS.txt
"$ANDROID_HOME/build-tools/36.0.0/apksigner" verify --verbose --print-certs DayTrace-v0.1.0.apk
```

只在核对通过后手动确认安装。签名不匹配时停止操作，保留现有数据。
