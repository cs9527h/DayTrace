# 性能基线

## 主机数据集

```sh
./gradlew :app:testDebugUnitTest --tests io.daytrace.app.StoreScaleTest
grep StoreScale app/build/test-results/testDebugUnitTest/TEST-io.daytrace.app.StoreScaleTest.xml
```

Robolectric SDK 34，按 100、1000、10000 条逐步扩充，每条相差 12 小时，跨约 13.7 年，第一条附加 10 万汉字。batchMs 包含检查本地状态与分批事务插入，readMs 包含 SQLite 整表读取与照片关系组装，scanMs 包含实际关键字及标签过滤、日期分组与排序，saveMs 是单次更新到事务完成。每档只采样一次，不能把主机 JVM 运行时间当成手机耗时。

## 设备数据集

```sh
./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.daytrace.app.MediaLifecycleTest
```

仅在独立测试设备上运行。hundredImages 生成 100 张 96×64 示意 PNG，原图与压缩各半，测量生成、导入、缩略图、持久化、回读与 SHA-256 完整性检查总时间，另有共享图片、损坏修复与备份回环用例。小图结果不能外推到真实高像素照片。

## 仍需测量

真实设备冷启动、热启动、点击到键盘可用、端到端保存、列表帧耗时、月历切换、图片解码峰值内存与计划备份耗电。按设备型号、系统、ABI、构建类型、温度与数据量分组，保留 Macrobenchmark 结果与 Perfetto 轨迹，至少报告中位数与 P95。主机计时不能替代这些验收。

当前首页 Flow 每次更新重读全部记录，在后台执行，界面列表惰性渲染。长历史数据库还需要测量并评估分页或增量索引。未建立可对比的设备基线前，不宣称满足手机端流畅度目标。

## 本地采样 · 7930df5

主机限额 2 个逻辑 CPU、8 GiB，JDK 17，Gradle 8.13，SDK 34 Robolectric。与 R8 和无 KVM 的模拟器共享 CPU。下表单位 ms，保留 2 位小数。只记录一次结果，未做热身或多次取样。

|累计条数|分批新增|整库读取|筛选分组|单次 SQLite 更新|独立时间轴构建|独立搜索|
|---:|---:|---:|---:|---:|---:|---:|
|100|70.25|16.49|20.73|5.55|1.19|16.36|
|1,000|283.23|95.07|34.53|12.23|34.15|69.52|
|10,000|1556.84|207.20|92.35|0.78|222.00|257.21|

前四列出自 StoreScaleTest，后两列为 JournalIndexTest 独立输入。单次更新不含界面刷新。不同列的集合和检索词不同，不能相加。百张小图用例主机耗时 2621.45 ms。

Android 8.0 x86_64 软件模拟器上，Debug 的百张小图用例记录 122887.48 ms。实际模拟器上曾出现跳帧，不能由截图推断帧率。相同设备启动早期 Debug 包的 ActivityManager Displayed 为 53796 ms，首次安装的签名候选包为 25483 ms。两次 am start -W 都先达到等待超时，之后才收到系统首帧通知，首帧包含加载状态。不能将两次差值视为优化收益。模拟结果不足以设定真机性能目标。

下一轮优先比较记录增量更新和现有整库重读，分别保留 100、1,000 和 10,000 条数据。启动另测首个可点日期和输入行获取焦点，保存另测正文在单日列表可读。保留相同测试机和后台负载，记录系统动画、系统输入法、构建指纹与电量。

同签覆盖安装修复版后，在未并行运行主机编译任务的 Android 8.0 软件模拟器上，单次 am start -W 的 ThisTime、TotalTime 均为 5449 ms，WaitTime 为 6147 ms。样本量和负载不同，不将此数据用于推算真机启动速度。APK 为 2,429,364 字节，低于 25,000,000 字节限额。
