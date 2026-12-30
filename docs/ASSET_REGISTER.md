# 素材与授权台账

|位置|来源与许可|发布约束|
|---|---|---|
|docs/assets/logo.svg、res/drawable/mark.xml、mipmap-anydpi、theme.xml|本项目原创书页和日出矢量，Apache-2.0|自适应及单色图标复用同一原创路径|
|Stamps.kt、JournalChrome.kt、EditorTool.kt、PreferenceMark.kt、drawable/print_*.xml|本项目以 Compose 绘制邮票、导航和工具图形，Apache-2.0|日记照片为用户数据，不属于图形许可范围|
|Material 图标、Compose、AndroidX、Coroutines、Coil 及传递组件|依赖原作者，按照 POM 和各自 NOTICE 保留归属|锁定版本清单见 [libraries.txt](../app/src/main/assets/libraries.txt)，Apache-2.0 全文见 [LICENSE](../LICENSE)|
|应用文字|使用系统字体|不分发第三方字体文件|
|docs/screens/api26、docs/screens/jvm|DayTrace 运行时及专门生成的测试文字、图案|系统栏、系统文件选择器、键盘等属于原平台，保留在操作证据中。没有把系统图形提取为应用素材|
|图片测试夹具|测试代码生成 PNG、JPEG、WebP、EXIF 和极小 GIF 夹具|不得改用私人照片。异常样本应在隔离环境生成|
|Gradle Wrapper|Gradle 官方工具，Apache-2.0|发行 ZIP 使用 gradle-wrapper.properties 固定摘要。工具不进入应用|
|GitHub Actions|工作流引用官方 actions、gradle/actions、android-actions/setup-android 和 reactivecircus/android-emulator-runner|锁定完整提交，第三方任务无签名密钥，升级先审核动作代码和依赖|

## 检查边界

本轮对 releaseRuntimeClasspath 的 126 项坐标核验 POM。113 项标为 The Apache Software License, Version 2.0，9 项为 The Apache License, Version 2.0，4 项为 Apache-2.0。打包的 libraries.txt 与 Gradle 解析结果逐字节一致。对同一批坐标运行 OSV，未返回匹配。该检查只说明查询时的公开记录，不能替代供应链审查和专业法律意见。

本项目没有取得原参考产品品牌、程序、字体或图片的再分发授权。沿用已有 [交互分析](REFERENCE_ANALYSIS.md)，只有开放设计结论进入仓库。工作区本轮可见的附件中未找到原录屏和日记.zip，没有重新解包或运行外部程序。发布前检查每个可达历史文件的路径、凭据模式及与本地参考图的 SHA-256 相等性，另行检查提交身份和运行截图来源。摘要匹配不能发现所有衍生素材。

## 名称

检索发现 [DayTrace Android 产品](https://daytrace.indostra.com/) 和 [拾光日记 iOS 应用](https://apps.apple.com/cn/app/id6826778339)，均与本项目无关联。软件名称存在混淆风险。沿用所有者指定的中英文名称和包名。上线推广前仍需按目标市场核对商标登记、类似标识、应用商店及相关类别。

## 90b8eff 打包检查

从签名 APK 读回 assets/LICENSE、assets/libraries.txt，分别与根目录 LICENSE 和应用声明文件逐字节比对。两个 ABI 的 libandroidx.graphics.path.so 均有三个 LOAD 段，对齐值均为 0x4000（16 KiB）。APK 也通过 zipalign -P 16 -c 4 检查。未在 16 KiB 页大小的 arm64 真机验证。

## 1114bc0 视觉资源

十二幅原创画面为山湖、窗台、灯塔、春花、帆船、咖啡、露营、电车、飞鹤、冬屋、橙子与热气球。资源随项目按 Apache-2.0 提供。邮票齿孔、邮戳、书页和日出标志、工具栏与设置符号在项目内绘制。参考应用素材和操作截图不进入仓库或 APK。
