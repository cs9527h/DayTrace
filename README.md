<div align="center">
  <img src="docs/assets/logo.svg" width="96" alt="拾光日记标志">

  <h1>拾光日记 · DayTrace</h1>
  <p>拾起时光，记录日常。</p>
  <p><a href="https://github.com/cs9527h/DayTrace/releases">版本下载</a> · <a href="https://github.com/cs9527h/DayTrace/issues">反馈建议</a></p>

  <p><a href="https://github.com/cs9527h/DayTrace/actions/workflows/checks.yml"><img src="https://github.com/cs9527h/DayTrace/actions/workflows/checks.yml/badge.svg?branch=main" alt="Android 自动化验证"></a> · Android 8.0+ · Apache-2.0</p>
</div>

拾光日记是一款轻量、安静、离线优先的 Android 日记应用。打开月历，点击加号，写一句话或选择几张照片，随手保存。没有必填标题、账号、订阅、广告或追踪。

## 下载与试用

**目前处于开发预览阶段，尚无公开稳定版 APK。** 应用版本 0.1.3（4）开发候选。源码已经公开，正式签名包仍需完成真机与发布验收。公开下载以 [官方版本页](https://github.com/cs9527h/DayTrace/releases) 为准；不要把未签名 CI 制品当作升级包。

[安装与真机验收](docs/INSTALL.md) · [项目状态](docs/PROJECT_STATUS.md) · [已知限制](docs/KNOWN_ISSUES.md)

## 界面预览

以下为早期签名候选在 Android 8.0 模拟器上的运行截图，数据为合成样本；当前邮票与视觉细节已更新，截图待真机验收后重拍。

<p align="center">
  <img width="23%" src="docs/screens/api26/ux-month.png" alt="月历">
  <img width="23%" src="docs/screens/api26/ux-ime.png" alt="快捷记录">
  <img width="23%" src="docs/screens/api26/ux-timeline.png" alt="图文时间轴">
  <img width="23%" src="docs/screens/api26/ux-photo.png" alt="全屏原图">
</p>

*以上是较早签名候选（35e3e79）在 Android 8 模拟器上的实际运行截图，内容均为合成样本，不代表最新视觉重构版本。[视觉核验](docs/UI_CHECKS.md) · [正在开发的视觉重构](https://github.com/cs9527h/DayTrace/pull/11)。*

## 核心功能

- **随手记录：** 无标题快记、历史补记、本地草稿、撤销重做、拍照和图片选择；天气、心情、标签均可选。
- **回顾日常：** 月历、单日、时间轴、全屏照片、搜索、收藏、回收站。
- **个性外观：** 深浅主题、可调字号、简体中文、繁体中文和英文。
- **数据可携带：** [完整 ZIP 备份与恢复](docs/BACKUP_RESTORE.md)、定期目录备份、[JSON / Markdown / HTML / CSV 导出](docs/DATA_FORMAT.md)。
- **离线优先：** 无 INTERNET 权限，可选 PIN、密码及设备支持的强生物识别。

应用锁仅限制界面访问，不等于文件加密。日记数据库、照片和普通 ZIP 没有额外的应用层加密。卸载或清除数据前，请保留并验证独立备份。第三方输入法、相机、存储服务有各自的隐私政策。目前尚未实现云同步与经验证的第三方日记迁移。

[隐私说明](PRIVACY.md) · [安全说明](SECURITY.md) · [路线图](ROADMAP.md)

## 本地构建

JDK 17、Android SDK 36、Build Tools 36.0.0，最低 API 26，支持 arm64-v8a 与 x86_64。设置 ANDROID_HOME 后使用仓库自带 Gradle Wrapper。

```sh
git clone https://github.com/cs9527h/DayTrace.git
cd DayTrace
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Windows 使用 `gradlew.bat`。调试包名为 `io.daytrace.app.debug`，与正式应用独立安装。发布构建默认未签名。仅在空白测试设备上执行 `./gradlew :app:connectedDebugAndroidTest`。

## 参与项目

欢迎提出设计建议、提交可复现的问题以及小范围的代码改进。请使用虚构日记与合成图片，不要公开私人数据、完整备份或未脱敏日志。

[问题反馈与功能建议](https://github.com/cs9527h/DayTrace/issues/new/choose) · [贡献指南](CONTRIBUTING.md) · [社区行为准则](CODE_OF_CONDUCT.md) · [架构](docs/ARCHITECTURE.md) · [测试报告](docs/TEST_REPORT.md) · [性能记录](docs/PERFORMANCE.md)

## 开源协议

项目采用 [Apache-2.0](LICENSE) 协议。[第三方声明](NOTICE) · [资源与授权台账](docs/ASSET_REGISTER.md) · [更新记录](CHANGELOG.md)。开源协议不代表可以使用无关的第三方素材或商标。
