# 拾光日记接续

只操作独立的 DayTrace 仓库。先读 docs/PROJECT_STATUS.md，再按需要读架构、数据格式和测试报告。用户要求保留中文名。稳定包名 io.daytrace.app，debug 使用 .debug 后缀。正式版必须沿用项目证书。

- 私人参考素材、真实日记、ZIP、密钥和截图源留在 Git 外。公开图片只能由本项目运行时和合成测试数据生成。参考结论见 docs/REFERENCE_ANALYSIS.md。
- 核心路径是加号、文字或图片、保存。禁止加入登录、追踪、广告、会员、强制网络和服务器依赖。
- 修改存储时保护原始数据及关联图片，禁止破坏性迁移。新增字段同步维护备份格式、预览、冲突处理、导出、迁移与回归用例。不得记录正文或秘密。
- 使用 JDK 17、SDK 36 和 Gradle Wrapper。执行 `./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleDebugAndroidTest :app:assembleRelease`。在空白测试设备上执行 `./gradlew :app:connectedDebugAndroidTest`。测试目录的合成图片和文字不得替换为真实数据。
- 工作按小步提交，更新状态与验证证据。禁止跳过失败用例、放宽签名或发布门禁。发布操作与秘密管理见 docs/RELEASING.md。无权限时只交付候选资产和阻塞报告。
- S3 同步工作只在独立分支进行。未经脱敏真实样本验证，不可宣称兼容外部应用导出。
