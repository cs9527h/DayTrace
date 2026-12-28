# 应用架构

一个 Android 应用模块，Kotlin、Compose、Material 3、API 26–36。应用进程不申请互联网权限，不提供远程服务。数据库和照片是唯一持久数据源，系统文件选择器连接用户指定的备份位置。

## 路径

- MainActivity 用 FragmentActivity 承载 Compose 和 AndroidX 生物识别。Session 在配置改变时保留编辑目标和锁定状态。应用锁在启动与恢复前检查，锁定状态不组合日记内容。
- Journal 按日记保存时的时区显示年月日。JournalIndex 在 Default 调度器过滤、排序和分组。LazyColumn 用稳定主键，月份用 HorizontalPager，当前月从选日推导。索引不是分页索引，长历史仍有重读成本。
- EditorHolder 在旋转时保留 EditorSession。编辑中的 TextFieldValue 在进程内保留光标与撤销栈，正文、可选信息与附件引用写入单一 SQLite 草稿。串行写入合并进行中的中间状态，保存事务同时替换正文并删除对应草稿。进程被强杀只能恢复最后一次提交。退出已有草稿必须先处理它。
- Store 采用 SQLiteOpenHelper v1。records 用 slot 区分已保存项和唯一草稿，links 用外键和位置连接 media。单进程应用实例共享互斥锁。失败回滚，无破坏性升级。旧版升新必须增加明确迁移与夹具测试，未知版本拒绝读写。数据库损坏时保留原文件。
- Photos 限制输入大小、尺寸、像素和解码采样。工作目录中预处理后再发布原图与缩略图，数据库提交之前发生的崩溃可能留下孤儿文件，在下次首次开库时回收。用户主动永久删除时只移除回收站中且无人再引用的附件。删除不能保证清除闪存物理副本。
- Archive 验证结构、预算、重复键、文件列表、摘要和图片后提供预览。合并前再次验证文件与本地冲突摘要，事务写入新增数据。普通 ZIP 无认证，摘要检测损坏，不能证明来源。ScheduledBackup 在用户明确授权目录后使用 WorkManager。
- Appearance 与非正文偏好由 SharedPreferences 保存，配置极小。Guard 单独保存验证材料。切勿将口令、密钥、日记正文、URI 或图片写入日志和错误报告。

## 演进

保持已发布的 applicationId、证书、数据库路径、UUID 和时区字段稳定。更改数据结构时，分别考虑数据库和 ZIP 格式版本。下一步优先测量滚动、内存与备份上限，再决定是否切换分页查询或迁移至 Room。
