# 拾光日记 0.1.0 (1) · 候选交接

[公开 main](https://github.com/cs9527h/DayTrace/tree/main) 的本轮应用提交为 [abebef8](https://github.com/cs9527h/DayTrace/commit/abebef8fba2aaf899474bbfd7334fbeb527f9e58)。最新交接提交可用 `git log -1 --oneline -- docs/PROJECT_STATUS.md` 获取。文档、截图更新不改变构建输入。未打发布标签，未建立 Release 或草稿。正式发布须等项目所有者明确确认。

## 构建与校验

- io.daytrace.app，Android 8.0（API 26）至目标 SDK 36，arm64-v8a、x86_64。DayTrace-v0.1.0.apk 为 2,445,748 字节，SHA-256 为 `a50ad70fc3a28765d9e59c316de9b531ec9c49be6ba2fdeea2036e28e0b0460d`。
- 既有 RSA-4096 证书，v2、v3 签名均通过。证书 SHA-256 为 `fd92fda4bcea233677ab8b9efe2debe4634ef43f8e9c0cd8ddbf390c3d303ef9`。参见 [安装](INSTALL.md) 与 [签名恢复步骤](RELEASING.md)。
- [远程 CI](https://github.com/cs9527h/DayTrace/actions/runs/52427552804) 的构建及两个模拟器任务通过。API 26 和 API 36 各 10 项 Debug 测试。主机 JVM/Robolectric 47 项通过。Lint 0 错误、23 警告。[测试明细](TEST_REPORT.md)、[视觉核验](UI_CHECKS.md) 和 [性能样本](PERFORMANCE.md) 分别区分版本和环境。
- 保留单模块 Kotlin、Compose 和 SQLiteOpenHelper v1。事务、外键、串行写入、Flow 刷新。原图在应用私有目录，ZIP 可迁移。SharedPreferences 存偏好，WorkManager 按授权调度。Keystore 支持应用锁。数据库、照片、普通 ZIP 均未做应用层加密。

## 已实现

- 月历、原创邮票、周条、单日、时间轴、详情和返回。简繁中文及英文，跟随系统或手动深浅色，字号、图片质量和默认首页可调。
- 无标题快捷记录、照片多选与外部拍照、图片预览与缩放、保存到文件、单草稿恢复、撤销重做、可选日期时间、标签、心情、天气、收藏、回收和回顾。
- 搜索和筛选、图片校验、ZIP 预览合并、JSON / Markdown / HTML / CSV 阅读副本。安全边界见 [隐私说明](../PRIVACY.md) 和 [格式限制](DATA_FORMAT.md)。未做无损第三方迁移。
- 源码、CI 配置、Apache-2.0、原创图形、36 帧分析和合成数据运行截图已纳入 Git。外部参考包、真实日记、APK、凭据和签名私钥均不入库。

## 本轮修改

- 处理 Android 8 设备浅色、应用深色时系统三键栏对比不足的问题，保持图标亮度和底色同步。新增 scripts/check-navigation.py 和签名包实测，见 [视觉核验](UI_CHECKS.md)。
- 复现并修正冷启动首次打开单日只见日期的现象。单日独立布局直接观察浏览索引。API 26 签名包覆盖后核验文字和原图，再次强停重开后复查。

- 保留首次点击意图，改善快速连续记录、草稿恢复与输入焦点。调整月历、时间轴层级和照片留白，复用浏览索引，保留阅读位置。搜索输入框与结果列表分离。标签管理用全高页面，确认影响数后可批量重命名、合并或移除，避开回收站与正在编辑的记录。
- 加固备份中央目录、CRC、写入与恢复中断保护，照片另存验证目标、原件与输出。补充应用锁恢复与锁定计时测试。仍无 INTERNET 权限，版本页由用户主动打开。
- 保留本地原始历史。公开提交作者与提交者采用所有者批准的 GitHub noreply，内容树一致，提交哈希与交接前历史不同。后续优先从公开 main 开发。实验分支 experiment/s3 留在独立分支及交接包，仅含版本图与附件决策，既有 6 项独立用例，未并入主线。

## 正式发布前

1. 所有者分别保管签名容器与密码，验收双份离线备份、独立恢复、受保护发布环境及必要秘密。工作区隔离重签成功不能证明离线可恢复。GitHub 代码写入已可用，集成对仓库管理功能返回 403，管理员需另核对主分支保护、Actions 权限及 About 介绍和 Topics。
2. 按 [真机清单](INSTALL.md) 验证 arm64、相机、多选、系统文件提供者、强生物识别、后台锁和轮转、输入法、大字体与 TalkBack。复测快速导航、长期内存、真实满盘和进程中止，验证可独立还原。尚无已发布旧版本可测真实跨版本迁移。
3. 处理 [同名风险](ASSET_REGISTER.md)，核对许可与签名后再评估草稿门禁。不要用候选作为私人数据唯一副本。未实现自动联网更新、云同步或经样本验证的外部迁移。本轮不启动下一版本。更多限制见 [已知问题](KNOWN_ISSUES.md)。
