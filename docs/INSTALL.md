# 0.1.0-rc.1 候选安装与真机验收

仅使用项目所有者交付的签名候选文件或 [官方版本页](https://github.com/cs9527h/DayTrace/releases) 中已核验的对应资产。草稿只有维护者可见。不要将 Pull Request 制品、未签名 APK 或第三方镜像当作更新。版本 0.1.0（1），包名 io.daytrace.app，支持 Android 8.0 以上的 arm64-v8a 和 x86_64。

1. 先在旧版本设置中导出新的完整 ZIP 并重新选择它，核实预览中日记和照片数。保留一个独立的旧副本。普通 ZIP 包含草稿、回收站和原图，不加密。
2. 在下载目录执行 `sha256sum -c SHA256SUMS.txt`。使用 Android Build Tools 的 `apksigner verify --verbose --print-certs DayTrace-v0.1.0.apk`，证书 SHA-256 应为 `fd92fda4bcea233677ab8b9efe2debe4634ef43f8e9c0cd8ddbf390c3d303ef9`，对照可信来源。签名不一致时停止，不要卸载旧版本。
3. 从系统文件管理器打开 APK，按需临时允许安装后确认，随后关闭该授权。开发者也可在专用测试机用 `adb install -r DayTrace-v0.1.0.apk`。Debug 包独立安装，数据不共享。
4. 验收先使用合成数据。连续从加号写三条、补记一天、切到时间轴再回月历、打开原图并另存。强停前等草稿落盘，重开后核对时间与原图。分别验证相册多选、相机、锁屏、深浅色、字号、输入法和横屏。
5. 在备用设备或独立空白测试环境合并 ZIP。核对图文、日期、收藏、回收站和草稿，重复导入应不追加相同记录。不要在唯一资料所在的设备清除数据。遇到异常，记录 Android 版本和可复现步骤，不提交私人内容。
