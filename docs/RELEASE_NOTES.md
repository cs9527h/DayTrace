# 拾光日记 · DayTrace v0.1.0-rc.1

拾起时光，记录日常。

这是供试用的候选包。Android 内的版本仍是 0.1.0 (1)，应用 ID 为 io.daytrace.app。支持 Android 8.0 及以上的 arm64-v8a、x86_64。源码见 [35e3e79](https://github.com/cs9527h/DayTrace/commit/35e3e799f0d1fd0c7123d895fb54c750f0c7c4db)。

## 这次打开日记会看到什么

- 月历只保留一个年月入口。照片直接作封面，文字日记有十二种原创邮票，空白日子保留浅邮戳。
- 时间轴按天相连，短日记不再被固定高度撑开。点日期看当天，点正文看详情，点照片进入原图预览。
- 点加号即可输入。写长文时可以展开面板，撤销、重做和发送留在手边。插图栏随照片出现，保存成功后面板收起。
- 月历、时间轴、单日、搜索、设置和原图有不同的进退方向。双击图片围绕触点缩放，新手势可打断动画。

## 安装前

1. 先在旧版本导出完整 ZIP，重新选择它，核对预览中的日记与附件数，保留独立副本。普通 ZIP、日记数据库和原图没有应用层加密。应用锁仅保护界面。
2. 核对 DayTrace-v0.1.0.apk 和 SHA256SUMS.txt。证书 SHA-256 应为 `fd92fda4bcea233677ab8b9efe2debe4634ef43f8e9c0cd8ddbf390c3d303ef9`。证书不同请停止，不要卸载旧版本。
3. 使用系统文件管理器确认安装。先用合成数据试写、看原图、试备份和恢复。不要把候选版当作唯一日记副本。

全程可离线使用，无广告和追踪。无 INTERNET 权限，检查版本只在主动点按后打开外部浏览器。没有云同步或第三方无损迁移。真机输入法、arm64、实拍、多选、强生物识别和长期后台轮转仍需验收。软件模拟器会掉帧。

[安装步骤](https://github.com/cs9527h/DayTrace/blob/main/docs/INSTALL.md) · [已知限制](https://github.com/cs9527h/DayTrace/blob/main/docs/KNOWN_ISSUES.md) · [验证记录](https://github.com/cs9527h/DayTrace/blob/main/docs/TEST_REPORT.md)
