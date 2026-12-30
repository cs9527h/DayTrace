# 0.1.0 候选验证

## 界面候选 35e3e79

- [远程检查](https://github.com/cs9527h/DayTrace/actions/runs/52546601700) 构建、API 26 和 API 36 三项成功。两个模拟器各完成 10 项 Debug 仪器化。主机 52 项 JVM/Robolectric 全部通过，无跳过。保留之前 47 项，新增 MotionTest 三项及 ScreenTest 两项。导航压力用例每次五轮切换，未据此推断长期零崩溃。
- Lint 0 错误、23 警告。126 个运行依赖的声明许可证通过清单检查，OSV 本次无返回匹配，不能排除未收录漏洞。已扫描公开历史的文件与合成截图来源。
- 远程 CI 的 R8 产物使用原证书签名，APK 的版本、SDK、两种 ABI、签名、权限及对齐验证通过。通过 GitHub 连接器取回未签名制品，核对 Actions 归档摘要和嵌入提交后，在本地签名。Android 8 软件模拟器同版本覆盖旧签名包，重新拉取安装文件与签名交付包逐字节一致。未在 arm64 硬件上实测。
- 数据层与档案代码没有变动。主机归档与损坏回归随本轮重跑。下述旧版 SAF 手测只作为历史证据。

## 历史版本 abebef8

- [CI 构建、API 26 和 API 36](https://github.com/cs9527h/DayTrace/actions/runs/52427552804) 通过。本地 47 项 JVM/Robolectric 无失败或跳过，两个系统各 10 项 Debug 仪器化。Lint 0 错误、23 警告。最终签名 APK 及指纹见 [交接状态](PROJECT_STATUS.md)。已在同一 Android 8 模拟器从 90b8eff 同签覆盖，回读与交付文件相同，旧照片和文字仍在。核对系统导航键、日页、原图、快记、搜索和三轮重启。运行截图和对比度检查见 [UI 核验](UI_CHECKS.md)。
- 自 90b8eff 以来生产代码仅调整主窗口系统栏配色，存储与归档代码未变。以下设备备份结果来自该调整前的签名包。通过 Android 8 系统文件界面新建一份 ZIP，应用提示写入校验通过。重新选择文件，预览为 4 篇、1 张照片、4 重复、0 冲突。确认合并新增 0 篇。再次导出，两份 ZIP 各 18,069 字节。ZIP 文件摘要不同，解包后的 journal.json 解析结果、设置和照片摘要一致，CRC 与清单通过，16 位 PNG 与原样本 SHA-256 一致。重复合并不等于异机空库还原。
- 补测同一模拟器的应用锁设置提示、繁中和英文显示、图片校验通过与定期备份说明。未录入个人凭据，未验证物理生物识别或长期后台运行。

## 单日修复版 90b8eff

- [远程构建与两套模拟器](https://github.com/cs9527h/DayTrace/actions/runs/52425786407) 通过。主机 JVM/Robolectric 47 项全部通过，原始 29 项按名称核对保留。API 26、API 36 各 10 项。新增从默认月历首次进入有两条记录的日期，检查两条内容后返回无记录的今天。
- 该回归场景在修改前的主机测试上也通过，不能单独覆盖签名包异常。f80e288 的本地签名包在覆盖启动和强停重开后各一次显示日期而缺少正文。时间轴、搜索和再次进入均能读到记录。将单日从月历惰性列表中独立，直接订阅索引，区分读取中和当天没有记录。详见 [实测对照](UI_CHECKS.md)。
- 旧基线 0232ada2… 同签更新到 f80e288，再覆盖到 90b8eff。两个版本号相同。每步保存安装前后的 APK 摘要、系统首次安装时间及更新时间。比对安装后回读文件和本次交付 APK，字节一致。应用可启动，合成照片、旧文字和上一次新写内容保留。数据库 schema 没有升级。
- 发布前继续检查 [已知限制](KNOWN_ISSUES.md)。签名包验证仅覆盖本地 Android 8 软件模拟器。远程两套系统使用调试版，禁用了系统动画，不能证明签名包的速度或真机体验。

## 前一中间构建 f80e288

以下短哈希指向 GitHub 公开历史。文末的旧版数据和旧 SHA 保留作对照，切勿用于核验本次下载。最新包见 [项目状态](PROJECT_STATUS.md)。

- [GitHub Actions](https://github.com/cs9527h/DayTrace/actions/runs/52424265568) 使用 x86_64 模拟器。[API 26](https://github.com/cs9527h/DayTrace/actions/runs/52424265568/job/162167693860) 和 [API 36](https://github.com/cs9527h/DayTrace/actions/runs/52424265568/job/162167693694) 分别完成 9 项 Debug 仪器化测试。包括系统 Keystore 验证器重建和错误输入、16 位 PNG 全尺寸解码、百图、内容嗅探及 EXIF、共享原图备份往返、连续记录、草稿和导航。两套相同用例分别运行，不能按 18 个不同功能计数。
- 本地执行 testDebugUnitTest、assembleDebug、assembleDebugAndroidTest。46 项通过，0 失败，0 跳过。保留原 29 项。新增 17 项含首次读取时的加号、草稿读失败重试、连续记录、重复导航、标签批量变更和过期预览、归档中央目录大小及 CRC 不符、进程中断后恢复、输出目的地及回读、应用锁计时与固定外链。设备与主机有共享用例。
- 中间版 c0f692c 在本地 API 26 x86_64 软件模拟器分批通过附件 4 项（109.613 s）、编辑及浏览 3 项（247.406 s）、导航 1 项（420.317 s）。导航压力每轮切换月历、单日、时间轴、搜索无结果和命中，100 条合成记录重复 5 轮。未再次触发此前的绘制崩溃。切页中间帧有内容交叠，长时间压力和真实设备帧率仍待验证。
- [早期 CI](https://github.com/cs9527h/DayTrace/actions/runs/52328662327) 缺少 sdkmanager，改为显式安装命令行工具。[后续 CI](https://github.com/cs9527h/DayTrace/actions/runs/52329747396) 的标签操作用例与本地主机同时暴露 AppNotIdleException。将随输入法调整的对话框改为独立全高布局，重跑专项及完整测试。未放宽用例时限或跳过失败项。
- Android Lint 0 错误、23 警告。原 15 处 UseKtx 中 10 处外观等偏好改用 KTX，5 处仍显式检查 commit 返回值。12 条 GradleDependency、4 条 NewerVersionAvailable、2 条 AndroidGradlePluginVersion 是可用版本提示，安排独立升级回归。未禁用规则。126 个运行时依赖通过许可白名单，OSV 查询无匹配，范围见 [台账](ASSET_REGISTER.md)。
- 验证了同一环境内隔离复制既有签名容器后重签上一候选的未签名输入，产物与之前的 2,429,364 字节包一致。独立离线介质恢复尚需所有者执行。应用锁是访问控制，普通数据库、附件及 ZIP 均未做应用层加密。
- SQLite v1 没有已发布旧库。验证未知版本拒绝、满库回滚、失败后草稿保留、附件完整性、损坏数据库保护和导入恢复中断。真实设备耗尽空间、任意时刻断电、文件提供者异常、长期定期备份与跨版本升级仍未覆盖。

## 历史验证记录

以下按历史本地构建保留，早期哈希来自交接时的原始历史。主机测试由 Robolectric 提供，Android 8 为 x86_64 软件模拟器。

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

修复后应用代码为 0d267e1，新增测试提交 1a0e6aa。再次运行 testDebugUnitTest、assembleDebug、assembleDebugAndroidTest 全部成功。JVM / Robolectric 共 29 项，0 失败、0 跳过。新增的第 29 项直接检查 Coil 返回的软件位图为 640 × 640 且目标像素为绿色。未移除原 28 项。第二轮性能原始采样见验证包 host-1a0e6aa-performance.txt。

## 原图修复包 · 0d267e1

应用代码 0d267e1 经 R8 构建的 APK 为 2,429,364 字节，SHA-256 为 `dc095bcbb10ff07145206deaacce1b9ceda6ce26db3c59b106922494ba5cdb02`。assembleRelease 和 lintDebug 成功，0 错误、33 警告。v2/v3 验签、APK 大小、证书、版本和对齐检查通过。API 26 同签覆盖安装成功，从包管理器位置取回的 base.apk 与交付文件字节相同。覆盖后启动 TotalTime 7208 ms。仍为 versionCode 1，不代表跨版本迁移通过。

在外部原文件已删除的前提下，用修复包打开原先触发崩溃的同一张图片。实测原图全屏、双击放大、另存与返回均成功。通过系统文件提供者另存的 PNG 与初始样本逐字节相同。使用设置中的完整备份写入 ZIP，以独立脚本验证 CRC、清单中日记与附件的摘要、引用关系和图片内容。归档内含 2 条日记、1 张图片。选回原档，应用显示 2 条重复、0 条冲突，确认合并后实际新增 0 条。此操作验证幂等性，向空库恢复及共享附件的行为另见 MediaLifecycleTest。见 [模拟器流程记录](UI_CHECKS.md#修复后的签名包复验)。

## 分轮设备测试

- 首轮 Android 8 Debug 设备用例通过 4 项，耗时 330.734 s。覆盖编辑、浏览、附件往返和百图压力测试。
- 另一次 Debug 补测使用原图修复前的版本，2 项通过，耗时 1173.07 s。DeviceLockTest 通过 Android Keystore 启用密码锁，检查偏好中不含明文密码，重建 Activity 后拒绝错误密码、接受正确密码并停用。另一次重复运行的 imageIntegrityRoundTripAndSharedOwners 也通过。未验证实际生物识别硬件。上述测试与签名包人工验收分别记录。
- 原图修复后另跑 PhotoDecodeTest，API 26 通过，10.25 s。动态生成 16 位 RGBA，检查非硬件位图、大小和像素。

## 列表绘制异常

在上述原图修复版再次串行运行 EditorFlowTest、JournalFlowTest 和 MediaLifecycleTest 时，编辑器已通过，第二项发生主线程异常。Compose 1.8.2 在 GlowOverscrollNode 绘制子节点时抛出 IllegalStateException，LayoutNode should be attached to an owner，进程中断，后两项未执行。单独重跑 JournalFlowTest 在 49.116 s 后通过，说明问题间歇出现。首次失败与单独复现日志均在验证包中留存。没有证据表明问题仅发生在测试环境。

4fccabf 将各滚动状态绑定独立的列表组合，避免跨月历、单日、搜索复用相同的惰性布局。查询改变时仅新建结果列表状态，去掉旧结果的强制滚动请求，搜索框保持在列表之外。此项为针对绘制生命周期的防护，调用栈无法唯一证明根因。保留原断言和等待限制。发布前仍需在不同设备快速反复切换与长时间测试。

## 4fccabf 回归验证

离线重新构建 Debug 和 AndroidTest。testDebugUnitTest XML 逐项检查共 29 项通过，0 跳过、0 失败、0 错误。更新主机窗口实截，未放宽断言。Gradle Wrapper 使用预缓存的 8.13 发行 ZIP，先核对固定摘要，运行 `./gradlew --offline --version` 成功。编译使用同一版 Gradle CLI。工作流通过本地 actionlint 语法检查，尚未在 GitHub 运行。

同一 Android 8.0 x86_64 模拟器已替换 Debug 与测试 APK。分组结果如下，日志在验证包 evidence 目录。

|组别|用例|结果|总时间|日志|
|---|---|---|---:|---|
|原失败顺序|EditorFlowTest 后运行 JournalFlowTest|2 项通过|218.203 s|navigation-rerun.txt|
|附件与原图|共享引用和 ZIP 恢复、100 张图片、16 位 RGBA 解码|3 项通过|44.102 s|media-rerun.txt|
|独立复测|JournalFlowTest|1 项通过|62.401 s|navigation-repeat.txt|

共 5 项不同的用例，导航用例通过两次。DeviceLockTest 已在前一版本单独跑过，这次没有把它计入。原异常未再次出现，仍需长时间重复切换验证。签名候选包构建时 assembleRelease、lintVitalRelease 和 lintDebug 成功，0 错误、33 警告。

### 交付 APK 实测

源码提交 4fccabf，0.1.0（1），io.daytrace.app，签名 APK 2,429,364 字节，SHA-256 为 `0232ada26720367257ac226560a39d7f0b0daf115c1bb1465f61dbd41d1a367b`。项目专用 RSA 4096 证书，APK v2 和 v3 通过。校验包名、最低和目标 API、架构、禁止权限、大小、对齐与 ZIP CRC。覆盖安装成功，设备上 base.apk 经 cmp 与交付包相同。旧日记、时间和照片都保留，原图预览、单日、搜索和新建键盘见 [本次验收](UI_CHECKS.md#交付包实测)。同版本号覆盖没有验证下一版的数据结构升级。

启动模拟器时系统先后报告 com.android.systemui 和 android.process.media 无响应。二者均在安装本次签名包之前发生，保留了日志时间。界面提示点等待后恢复。低速模拟环境下，搜索返回后立即点击加号有一次没有打开编辑器，待时间轴稳定后再点正常，焦点和工具栏位置正确。此环境无法确认触摸延时，仍需真机快速操作测试。

## 构建依赖的限流复现与恢复

[35e3e79 第一次运行](https://github.com/cs9527h/DayTrace/actions/runs/52546601700/attempts/1) 主机任务下载 Android 14 的 Robolectric 镜像时收到 HTTP 429，9 个测试类初始化失败。保留失败记录，同一提交重跑后完整验证。后续为 CI 加入 Maven Central 预取。[第一次预取](https://github.com/cs9527h/DayTrace/actions/runs/52547775125) 的二进制响应未通过摘要校验。脚本改为只跟随 HTTPS 跳转，逐个验证 Central 镜像返回的数据，任何校验失败的文件不得进入本地依赖目录。POM 与 JAR 的固定 SHA-256 逐个与官方发布值核对。空缓存下载和 [1134ead 全部 CI 任务](https://github.com/cs9527h/DayTrace/actions/runs/52548143704) 通过。这两次 CI 配置变更未修改应用源码。

签名 APK 的原始 445 个条目逐一解压后与 CI 未签名包一致，另有三个签名条目。API 26 覆盖后首次安装时间不变，旧照片及 Lake、Sun、Sky、Dawn 等合成记录仍在。进入日页、预览、进入设置、改主题、编辑和保存已实测。旧软件模拟器的坐标脚本连续输入时有事件延迟，第二次输入误入图片预览。不能把这段录屏算作连续写入通过。
