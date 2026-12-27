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
