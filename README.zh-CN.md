<img src="docs/assets/logo.svg" width="88" alt="拾光日记标志">

# 拾光日记 · DayTrace

拾起时光，记录日常。 · [English](README.md)

打开月历，点中间的加号，写一句话或选几张照片，点右下角保存。也可以点过去的某一天补记。没有必填标题、账号、广告和打卡提醒。

**开发候选 · Android 0.1.2 (3)，尚未正式发布。** [GitHub 版本页](https://github.com/cs9527h/DayTrace/releases) · [安装与真机验收](docs/INSTALL.md) · [已知限制](docs/KNOWN_ISSUES.md)。请核对签名与 SHA-256，只安装已验证的候选包。试用请先用合成内容，保留独立备份。正式分发前的条件见 [项目状态](docs/PROJECT_STATUS.md) 和 [签名核验](docs/RELEASING.md)。

[当前候选校验信息](docs/PROJECT_STATUS.md) · [本轮视觉变化](docs/UI_CHECKS.md)

## 手机上怎样记录

以下为早期签名候选在 Android 8.0 x86_64 模拟器上的实际运行截图，依次为月历、系统键盘上方的快捷编辑器、图文时间轴和全屏原图；当前界面的邮票与视觉细节已更新，截图待真机验收后重拍。数据为合成样本，黑边来自模拟器屏幕设置。

<p>
<img width="24%" src="docs/screens/api26/ux-month.png" alt="月历">
<img width="24%" src="docs/screens/api26/ux-ime.png" alt="键盘上方的快捷编辑器">
<img width="24%" src="docs/screens/api26/ux-timeline.png" alt="同日图文时间轴">
<img width="24%" src="docs/screens/api26/ux-photo.png" alt="全屏照片">
</p>

下方为 SDK 34 Robolectric 原生图形模式运行 Compose 后的窗口图，数据由测试生成，未模拟系统键盘。[逐页核验与差异](docs/UI_CHECKS.md)

<p>
<img width="24%" src="docs/screens/jvm/calendar.png" alt="月历">
<img width="24%" src="docs/screens/jvm/timeline.png" alt="按天阅读">
<img width="24%" src="docs/screens/jvm/settings.png" alt="设置">
<img width="24%" src="docs/screens/jvm/night.png" alt="深色与放大字体">
</p>

## 能做什么

- 月历和时间轴一键切换，按日期查看多篇日记。可选标签、天气、心情和收藏。支持回顾、关键词和日期区间筛选、恢复已删除记录。
- 输入时写入本地草稿。可以展开编辑、撤销、调整时间、拍照或多选图片。原图模式复制到应用私有目录。节省空间模式会有损转码。
- 简体中文、繁体中文和英文。字号可调，主题可跟随系统。可使用 PIN、密码及设备支持的强生物识别。
- [完整 ZIP](docs/BACKUP_RESTORE.md) 包含日记、回收站、草稿、附件、外观及摘要。合并前可预览，已有记录冲突时保留本机内容。支持指定目录定期备份。也可以导出 [JSON、Markdown、HTML 或 CSV](docs/DATA_FORMAT.md) 阅读副本。
- 设置中可批量重命名、合并和移除标签。手动选择「查看版本更新」才会用外部浏览器打开 GitHub。
- 目前没有云同步、自动检查更新、经过验证的外部日记导入。请查看 [路线图](ROADMAP.md)。

应用没有互联网权限。数据归你，卸载前请先导出并验证备份。应用锁限制界面访问，数据库、照片和普通 ZIP 都没有额外的应用层加密。第三方输入法、相机与存储提供者有各自的隐私政策。详见 [隐私](PRIVACY.md) 与 [安全](SECURITY.md)。

## 本地构建

Android 8.0 起，最低 API 26，目标 API 36，arm64-v8a 和 x86_64。使用 JDK 17、Android SDK 36 和 Build Tools 36.0.0。设置 ANDROID_HOME 后在仓库根目录执行

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:assembleRelease
```

调试版包名带 .debug，与 io.daytrace.app 分开。Release 产物默认未签名。请在独立的空白测试设备上执行 `./gradlew :app:connectedDebugAndroidTest`。详见 [测试报告](docs/TEST_REPORT.md)、[性能记录](docs/PERFORMANCE.md) 和 [贡献指南](CONTRIBUTING.md)。

按 [Apache-2.0](LICENSE) 开源。[第三方说明](NOTICE) · [架构](docs/ARCHITECTURE.md) · [更新记录](CHANGELOG.md)

[资源与授权台账](docs/ASSET_REGISTER.md) · [GitHub Actions](https://github.com/cs9527h/DayTrace/actions/workflows/checks.yml)
