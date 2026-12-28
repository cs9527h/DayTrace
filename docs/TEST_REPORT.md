# 0.1.0 候选验证

以下为本工作区的本地结果。GitHub Actions 尚未在目标仓库运行。实际设备范围仅限 Android Emulator 的 Android 8.0 API 26 x86_64 软件模拟。主机测试的 Android API 34 由 Robolectric 提供。

## 复现

在 JDK 17、SDK 36、Build Tools 36.0.0 和 Gradle 8.13 上执行

```sh
./gradlew -I scripts/inventory.gradle :app:inventory :app:testDebugUnitTest
python3 scripts/audit.py
./gradlew :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
./gradlew :app:connectedDebugAndroidTest
```

只在全新的隔离测试机运行设备用例。不要连接有真实日记的设备。也可以在安装两个 Debug APK 后使用以下命令

```sh
adb shell am instrument -w -r io.daytrace.app.debug.test/androidx.test.runner.AndroidJUnitRunner
```

项目提供 Gradle Wrapper，本次云端使用同版已安装的 Gradle 二进制。验收截图按来源见 [逐页面记录](UI_CHECKS.md)。规模测试与采样限制见 [性能](PERFORMANCE.md)。

## Android 8.0 上已执行

- API 26 x86_64，系统 LatinIME，720 × 1280 显示器，内容 540 × 1200，密度 240。手动安装、启动 Debug，点击加号，确认系统输入法 mInputShown=true，输入合成文本，保存到单日，返回月历，切换时间轴。观察到底栏初版位置内缩，修正为三等分。实际截图保留版本差异。
- 第二次用 adb install -r -t 更新 Debug 包和测试包。AndroidJUnitRunner 返回 OK (4 tests)，330.734 秒。编辑器用例覆盖空保存、焦点、输入、撤销、重做、收放、关闭、草稿恢复、保存与清理。日记用例覆盖英文深色时间轴、详情编辑回调、月份选择取消、选日、返回及搜索。两项图片测试验证共享原图、删除最后一份引用、缩略图、ZIP 恢复、损坏检测与修复、100 张合成图的存储和清理。
- 上述四项在 3023ecd 对应的 Debug 代码上执行。后续新增异常照片保护、静态上下文收紧和图标资源整理。单独验证最终候选安装。更新同一版的调试包不能证明跨版本升级安全。

## 数据与安全范围

SQLite 初版 v1。测试包含旧库版本不受支持时拒绝迁移、数据库损坏时保留原文件、事务中间强制失败、并发写入、草稿重开、回收和恢复。不存在已发布旧库，首次变更表结构前必须增加真实迁移夹具。运行时使用 Android SQLiteOpenHelper，未使用 Room。

ZIP 先预检再合并，复核预览摘要。往返断言包括日记属性、回收站、草稿、附件原字节、重复跳过和冲突保留。拒绝路径穿越、超限清单、截断文件、非法 JSON、重复键和未知版本。四种阅读导出检查正文转义和私人草稿、回收站排除。尚未穷尽畸形图片、极端压缩比、低空间 SAF 和不同文件提供者的失败语义。

代码审阅未发现上传、遥测、主动记录日记内容和密钥的逻辑。系统拍照采用私有临时文件和 URI 授权。应用锁验证采用 Keystore HMAC、带盐 PBKDF2，备份排除凭据。数据库、附件和普通 ZIP 都没有额外应用层加密。未进行独立渗透评估或全设备网络抓包。依赖检查以 releaseRuntimeClasspath 的 Maven 坐标为范围，不覆盖构建插件、供应链或全部原生实现。

## 仍需真实环境验证

- Android 36 和 arm64 真机、低内存、大字体、刘海屏、无障碍、分屏和 IME 横屏。设备时区改变、进程强杀、照片选择和相机回调、生物识别和后台自动锁定。
- 真机首次和跨版本覆盖安装、大量原图、真实满盘、SAF 授权撤销、自动备份跨周期保留、外部存储中断、灾难恢复和长期使用。
- 安全审计、仓库 CI 和证书离线恢复演练。关键项未核验前不发布正式版。

## 主机验收与排障

7930df5 对应 :app:testDebugUnitTest 共 28 项通过，0 跳过。分组为 StoreTest 11、StoreScaleTest 1、JournalIndexTest 5、EditorFormattingTest 3、EditorFlowTest 1、JournalFlowTest 1、MediaLifecycleTest 2、ScreenTest 4。四项共享用例也在 Android 8.0 的调试设备上单独运行，不将其计为额外四个不同用例。

- 修复了子布局建立前请求焦点的竞态。测试补充等待编辑面板实际退出及搜索返回后底栏出现。手机、平板、横屏窗口检查和图片滑动检查成功。
- 数据库容量用同一连接的 max_page_count 限制，实际触发 SQLiteFullException。最初 SQLite 自动回滚后再次结束事务的错误会掩盖原异常。现在保留原错误并附加清理错误。验证重新开库旧正文与草稿均在，恢复容量后再次保存成功。
- 验证新库不会清理没有归属证明的原图，未完成写入有标记时才回收。备份恢复遇到未登记同名且字节不同的照片时中止，内容相同时重新关联。
- 运行时清单与应用内 126 项一致。OSV 查询未返回匹配，POM 许可通过允许列表。actionlint 1.7.7 通过。外部服务检查会随时间变化，发布前重新执行。

## Release 变体

- 使用 R8 及资源收缩。assembleRelease、lintVitalRelease 及 lintDebug 成功。Debug Lint 0 错误、33 警告，包括 15 条 UseKtx、12 条 GradleDependency、4 条 NewerVersionAvailable 和 2 条 AndroidGradlePluginVersion。未将警告隐藏或作为测试通过数。
- 两个构建均由项目专用 RSA 4096 密钥签名。第二个在第一个上以 adb install -r 安装。当时的中间 APK SHA-256 为 `b9a9a8328913af1df4c9f8373dcb7bb27cd892eeec18f6f31cc23fa2fcacbd5a`，2,429,364 字节，包名 io.daytrace.app，versionName 0.1.0，versionCode 1。v2/v3、证书指纹、zipalign -P 16、压缩包 CRC、目标 API 和 ABI 通过本地检查。
- APK 包含 arm64-v8a 和 x86_64 的 libandroidx.graphics.path.so。声明 USE_BIOMETRIC、USE_FINGERPRINT、WAKE_LOCK、RECEIVE_BOOT_COMPLETED、FOREGROUND_SERVICE 和应用作用域动态接收器权限。无 INTERNET、网络状态、读取图库、定位、麦克风或相机权限。
- 首份同签包 SHA-256 为 `806ebcbae6e4d52612dd21ea5f7fa6ccb97aabd09da05fc60d439e046fd491a1`。启动等待超时后 ActivityManager 记录首帧 25483 ms。模拟器实际 [月历](screens/api26/signed-calendar.png) 和 [键盘输入](screens/api26/signed-editor.png) 可见。旧包输入合成文本 Lake，未主动保存。随后覆盖安装包含 SQLite 满盘错误修复的候选包。am start -W 返回 Status ok、TotalTime 5449 ms、WaitTime 6147 ms。相同 versionCode，只验证同签替换。
- 独立分支 experiment/s3 的 14a5ee4 另有 6 项通过。使用 Gradle 8.13 内附 Kotlin 2.0.21 编译纯函数，以 JUnit 4.13.2 跑版本图、并发、删除、无效历史、一万代顺序和图片去重决策。未接入 S3 服务、凭据或加密，不计入客户端 28 项。

## 模拟器重启与回读

重启同一台测试设备，pm 返回 versionCode 1、versionName 0.1.0、minSdk 26、targetSdk 36，首次安装与覆盖时间分别为 03:49:57 和 03:55:32。由包管理器路径取回 base.apk，与当时的中间包逐字节相同，SHA-256 一致。重启后 am start -W 返回 Status ok，TotalTime 7090 ms。新包能继续旧包尚未提交的草稿，保留 Lake 与 03:51 时间，确认保存后出现单日记录。[截图链](UI_CHECKS.md#同签安装前后)

## 原图故障与修复经过

前述 b9a9a8 开头的包是中间验证包，禁止分发。Android 8.0 上实测合成 16 位 RGBA PNG（640 × 640，21173 字节，SHA-256 为 `25299988cf8ce67a9e8092f14be225eb712537142b581331dc1605b941b5159d`）。选择、保存、移除外部源文件、强停和重启后，缩略图可见，但点击原图时发生 SIGSEGV。调用栈为系统 libandroid_runtime 的 createBitmap、doDecode 和 BitmapFactory.nativeDecodeStream。之前只覆盖 8 位色的查看器测试未能发现此问题。

0d267e1 将原图、缩略图以及日历图片的加载集中到受尺寸限制的软件位图请求。文件保存及另存路径不转码。1a0e6aa 增加 PhotoDecodeTest，动态生成无元数据的 16 位 RGBA PNG，验证请求配置、实际解码位图类型、尺寸和像素。旧版本构建和测试记录保留用于追溯，不视为修复版的测试结论。

修复后应用代码为 0d267e1，新增测试提交 1a0e6aa。再次运行 testDebugUnitTest、assembleDebug、assembleDebugAndroidTest 全部成功。JVM / Robolectric 共 29 项，0 失败、0 跳过。新增的第 29 项直接检查 Coil 返回的软件位图为 640 × 640 且目标像素为绿色。未移除原 28 项。第二轮性能原始采样见验证包 host-performance.txt。
