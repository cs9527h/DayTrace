# 贡献指南

感谢参与拾光日记开发。项目以简体中文作为主要文档和社区交流语言，也欢迎其他语言的贡献。

## 开发前

- 阅读 [开发约定](AGENTS.md)、[项目状态](docs/PROJECT_STATUS.md) 与 [路线图](ROADMAP.md)。
- 报告问题或提出建议前，先查阅 [已有问题](https://github.com/cs9527h/DayTrace/issues)。
- 大规模界面、存储或依赖变更建议先讨论范围，再从公开的 main 创建独立分支。
- 保持轻量、离线优先的产品体验：打开、添加、记录、保存。不引入账号、广告、追踪或不必要的权限。

## 本地开发

使用 JDK 17、Android SDK 36、Build Tools 36.0.0 及仓库自带的 Gradle Wrapper。

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease
```

Windows 使用 gradlew.bat。在独立空白测试设备上执行 `./gradlew :app:connectedDebugAndroidTest`，绝不在私人日记唯一副本所在设备执行。按改动范围验证 API 26 与 API 36，正式发布前仍需 arm64 真机验收。详见 [测试报告](docs/TEST_REPORT.md) 与 [应用架构](docs/ARCHITECTURE.md)。

## 提交规范

1. 从公开 main 派生分支或 Fork 仓库，不强制推送共享历史。
2. 保持改动聚焦，并说明对用户体验的实际帮助。
3. 修复问题时附回归测试；界面变化附实际运行截图或录屏，注明提交、设备与验证限制，不把设计稿当作运行证据。
4. 存储改动需提供兼容备份、迁移与恢复样本、回退方案，并证明已有日记及图片不丢失。
5. 说明新增依赖、权限、许可义务与隐私影响；不得使用未经审核的第三方插画或参考产品原始素材。
6. 发起 PR，注明测试结果与尚未解决的问题。正式签名与发布由项目所有者按既有发布门禁完成。

## 隐私与安全

公开问题、测试及截图只使用虚构日记、合成图片与合成备份。禁止提交凭据、签名材料、私人参考素材或未脱敏日志。漏洞请遵循 [安全说明](SECURITY.md)，不要在公开问题中披露。

## 开源协议

贡献按 [Apache-2.0](LICENSE) 协议分发。只提交有权贡献的内容；如使用第三方素材或依赖，请注明许可，并按需更新 [第三方声明](NOTICE) 与 [资源授权台账](docs/ASSET_REGISTER.md)。
