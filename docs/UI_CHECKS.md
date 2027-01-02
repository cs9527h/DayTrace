# 页面核验记录

## 0.2.5 · sync/v1

核验项：首月与跨月月份大标题+橙色短线完整显示、滚动到底月份标题不被底栏切；时间线左栏当天邮票+两位日期号（今天亮橙圆）、同日多条只一枚邮票且发丝线分隔、照片只在正文网格；有日记天日历/时间线/单日/邮票墙默认邮票一致，空邮票淡紫细线；星期与日期浅灰；页面转场新页滑入淡入无文字透叠、返回不停顿，弹窗/菜单入场且关闭即移除，加号原地淡入淡出，开屏轻轻浮现；个人页存储细条与数字对齐。真实手感仍待真机验收。

## 0.2.4 · sync/v1

用合成日记和图片运行 `ScreenTest`。检查 `calendar`、`month-1`、`month-2` 与 `tall-title` 窗口，标题和点击区同步收缩，星期栏与首周不相交。日历下限、跨年和闰月由 `CalendarMonthsTest` 覆盖。

重点复查从菜单进入收藏、回收站及个人页，滚动设置，打开日记详情与长按菜单。切换目的地后检查上一个页面已离开。窗口截图只能检查布局与遮挡，真实屏幕上的快速切换、连续滚动及输入法动画仍待验收。参考产品沿用既有逐帧记录。

## 35e3e79 · 对照 abebef8

本轮签名包在 API 26 的 x86_64 软件模拟器覆盖旧版，使用合成记录，保留旧图文和深色偏好。对照设备为相同分辨率。示例图来自应用运行，下面的早期编号保留作历史。

|位置|验收观察|
|---|---|
|[月历](screens/api26/ux-month.png) 与 [深色](screens/api26/ux-dark.png)|年月只出现一次，今日陶红圆点。文字邮票与浅邮戳相区分。对比多记录的 [JVM 窗口](screens/jvm/calendar.png)|
|[时间轴](screens/api26/ux-timeline.png)|同日多条按正文高度排列，日期列只出现一次。旧照片仍可打开|
|[系统键盘](screens/api26/ux-ime.png) 与 [连续写入](screens/api26/ux-timeline.png)|编辑器贴合输入法上沿，保存入口可见。另测 [320dp 长文](screens/jvm/narrow.png)|
|[设置](screens/api26/ux-settings.png)|统一图标、分组和开关。检查图标圆心，窄屏值仍需现场复核|
|[单日](screens/api26/ux-day.png) 与 [原图](screens/api26/ux-photo.png)|检查第一次进入、预览、原路返回与页面关联|

沿用 36 张参考图的观察和操作路径。本轮可访问旧版拾光日记录屏，未找到参考产品原始视频，未作原产品速度测量。软件模拟器有延迟，录屏不支持关于真机帧率的结论。

## 既往版本核验与编号

先看 [逐帧观察和操作条件](REFERENCE_ANALYSIS.md)。这里对应同一组编号，记录已看到的结果与差异。没有使用任何参考产品图片或文字。所有日记与图片由本项目测试生成。

- **模拟器** 为运行 Android 8.0 x86_64 的 Android Emulator。手动流程截取早期 Debug 包。左右黑边是 720 × 1280 物理屏幕显示 540 × 1200 内容的留边。测试设备允许截图。另有自动化用例中的英文深色页。
- **窗口** 为 Robolectric API 34 原生图形模式下 MainActivity 的 decorView 绘制。无系统栏和真实软键盘，支持检查同一提交的 Compose 排版。窗口样本见 [ScreenTest](../app/src/test/java/io/daytrace/app/ScreenTest.kt)，运行后输出在 app/build/reports/screens。
- **待测** 为代码已有路径但缺少相应设备证据。无入口表示当前范围未实现。不可据此表推断动作耗时或所有机型均通过。

## 本次签名候选 abebef8

Android 8 系统为浅色，应用独立选择深色。旧包只改变系统键亮度，系统导航背景仍偏白。修复后按应用主题设置 AndroidX EdgeToEdge 的背景及图标亮度。对[旧深色](screens/api26/prebar-night-month.png)、[新深色](screens/api26/rc-night-month.png)和[新浅色](screens/api26/rc-month.png)运行回归。三键中最低实测比值分别为 1.20、14.81、6.03，阈值 3。仅适用于此模拟器的三键布局，不代表手势导航或 TalkBack 已验收。

使用 Python 3 和 Pillow，在仓库根目录执行以下命令。旧包的 dark 检查预期失败。

```sh
python3 scripts/check-navigation.py dark docs/screens/api26/rc-night-month.png
python3 scripts/check-navigation.py light docs/screens/api26/rc-month.png
```

从深色月历第一次打开[昨日记录](screens/api26/rc-dark-day.png)，再用浅色简体中文复测以下主路径。下表 rc 图片均已更新为 abebef8。以下补充图保留自系统栏调整前的 90b8eff 签名包。[繁体中文](screens/api26/prebar-tw.png)、[锁设置](screens/api26/prebar-lock.png)、[备份回读](screens/api26/prebar-backup-end.png)、[预览](screens/api26/prebar-restore.png)、[重复合并](screens/api26/prebar-merged.png)、[照片完整性](screens/api26/prebar-integrity.png)。

## 单日与快记路径

API 26 x86_64、240 dpi、系统输入法、浅色。照片为项目图标合成样本，文字由测试输入。历史截图按版本标记。

|动作|实测结果|仍需确认|
|---|---|---|
|打开[月历](screens/api26/rc-month.png)，选有两篇的昨天|[第一次进入](screens/api26/rc-day.png)可见两条时间和内容。被选日期与今天分色，日期轨不遮正文|异常版本 f80e288 首次显示空白，旧证据留在验收包 before。需在真机继续复测|
|点照片并关闭|[预览](screens/api26/rc-photo.png)保留比例，单图可回到当天。缩略格使用裁剪|系统相册多选和厂商 HEIC 解码|
|回时间轴，点加号，输入并保存|[系统键盘](screens/api26/rc-write.png)上方可见正文、工具与发送键。[保存后](screens/api26/rc-saved.png)当天多条同组，前一天的原图和旧记录仍在|软件模拟器有明显延迟，不能证明真实输入速度或动画流畅|
|输入关键词|[搜索](screens/api26/rc-results.png)显示匹配项，键盘未盖住结果首行|大字体、候选栏切换及第三方输入法|
|打开更多、设置、管理标签|[设置](screens/api26/rc-settings.png)中找到[标签管理](screens/api26/rc-tags.png)，不占用常驻导航。批量更改由主机回归覆盖|超长标签和屏幕阅读器|
|三轮强停和切回后重进|[再次点昨天](screens/api26/rc-after-cold.png)，核对旧文字和旧照片。切换周条，复查今天刚保存的文字|后台长期回收、密集点击、真实满盘|

[主机收藏窗口](screens/jvm/favorites.png)与[主机回收站窗口](screens/jvm/trash.png)展示有内容的状态。下方原有逐帧表及历史截图继续保留作路径索引。

## 历史逐帧对照

|帧|已核验的结果|仍需检查或保留差异|
|---|---|---|
|01|[模拟器月历](screens/api26/calendar.png) 和 [多日窗口](screens/jvm/calendar.png) 均为七列，今日杏色。底部改为三等分|窄屏六周月份与系统超大字号|
|02|[模拟器单日](screens/api26/day.png) 有周条、时间列、加号。保存立即显示合成记录|历史补记后回退位置|
|03|JournalFlowTest 从正文进入详情，编辑回调带原 UUID|详情实际修改时刻后位置|
|04|[英文深色单日](screens/api26/dark-en.png) 的选日和内容一致|快速连续切日无串图|
|05|数据库验证同日多条，窗口有 [双图日记](screens/jvm/photos.png)|同日多图和超长正文交替滚动|
|06|[模拟器时间轴](screens/api26/timeline.png) 显示邮票、日期、正文和时间。对比 [多日窗口](screens/jvm/timeline.png)|切换两页分别保留滚动位置，未实现按月相互跳转|
|07|[全屏窗口](screens/jvm/viewer.png) 由实际缩略图点击进入。滑动后检查页码和原图中心像素，再返回|真机缩放、分享至文件提供者、旋转及 EXIF 样本|
|08|点年月调起选择月份，取消后能进入当天|滚轮确认跨年及字体适配|
|09|多日窗口可见底部操作区和左侧日期轨|折叠标题、末条避让和长距离滚动帧耗时|
|10|双图使用固定块，系统源文件已删除后仍能加载|多图高速滚动与缓存压力|
|11|十万字进入存储测试，正文支持按段展开|全篇展开与大字号选择复制|
|12|[系统键盘](screens/api26/editor-ime.png) 与输入面板同屏，工具栏及保存均在键盘上方|不同输入法和浮动键盘，响应延时待测|
|13|[窗口编辑器](screens/jvm/editor.png) 保留背景，检查空文禁用、撤销重做、展开收起、关闭恢复草稿及保存|系统相机和系统图片选择器完整回调|
|14|今日与周条选中使用不同颜色，单日右下能继续记录|跨午夜、真实时区变化|
|15|[空检索](screens/jvm/search-empty.png) 只显示提示和可选过滤，输入后显示 [结果](screens/jvm/search.png)|使用左侧返回代替右侧取消，筛选条件可见|
|16–17|更多菜单进入设置，回顾含天数和篇数|无账户中心，待测回收站及回顾全部路径|
|18–20|无小组件和票墙分享入口|年度回顾限本地记录|
|21–22|[设置](screens/jvm/settings.png) 的标题、组标题、主次文字与开关层次分明|页尾滚动、隐私项切换待复核|
|23|图片测试分别覆盖原图和节省空间|设置采用开关，未提供更多质量档位|
|24–25|ZIP 预览、合并和四种阅读导出已测|真实文件提供者拒绝权限及中断，未分年导出|
|26–27|从设置选择深色，返回后查看 [深色窗口](screens/jvm/night.png)|使用选择列表，无三列预览|
|28|简中和英文路径有图，繁中已提供|三语运行中来回切换与系统对话框语言|
|29–30|设置内选择 115% 后回到月历，标题和日期可辨|滚动位置和极大系统字号|
|31–33|附件篡改检测、修复、共享引用删除、回收恢复已测|实际确认框、撤销反馈和中断提示。无缓存清理及同步日志|
|34|版本来自构建配置，应用内带开源清单|页尾及许可阅读页待测|
|35–36|从设置返回时间轴再切到月历，核实第一日条数|滑动换月后反复切页、切后台和进程重启|

[横屏输入](screens/jvm/landscape.png) · [横屏保存](screens/jvm/landscape-day.png) · [平板输入](screens/jvm/tablet.png) · [平板保存](screens/jvm/tablet-day.png)

横屏 800 × 360dp、平板 1024 × 768dp 的测试窗口中，输入区获焦，保存按钮完整可用，保存后可见同一段文字。宽屏面板居中限宽。仍需真实 IME、旋转过程及分屏检查。

## 同签安装前后

[旧包输入](screens/api26/signed-editor.png) → [新包重启后](screens/api26/upgrade.png) → [继续写](screens/api26/recovered.png) → [保存](screens/api26/updated-day.png)

两份签名包均为 0.1.0（1）。测试文本 Lake 未在旧包中主动保存。使用 adb install -r 后重新启动设备并打开应用，底栏是笔形，中部显示继续草稿。轻触笔形恢复正文和原始 03:51 时间。键盘上方点击保存，进入单日列表。确认升级后的首屏三处底部操作位置。观察到收起键盘时底栏经过中间位置，软件渲染下可见过渡帧。需在硬件加速设备补测收起动画和输入响应。

## 原图预览回归

[加号输入](screens/api26/photo-entry.png) → [系统文件选择](screens/api26/picker.png) → [仅含照片](screens/api26/photo-only.png) → [同日两条](screens/api26/photo-day.png) → [重启月历](screens/api26/reloaded.png) → [时间轴](screens/api26/latest-timeline.png)

Android 8.0 上选择器回退至系统 OPEN_DOCUMENT。使用原创标志的 640 × 640、16 位 RGBA PNG，关闭节省空间。保存后删除选择器目录中本次生成的文件，强制停止并重新启动签名应用。月历与时间轴仍有缩略图，同日的文字记录仍在。首次全屏预览导致系统图片解码进程内原生崩溃。该包已撤下。后续验收必须验证原文件、全屏、另存后摘要和回到日记页，不能只根据缩略图推断原图可读。

## 修复后的签名包复验

[月历](screens/api26/current.png) → [时间轴](screens/api26/current-timeline.png) → [全屏](screens/api26/fullscreen.png) → [双击放大](screens/api26/zoom.png) → [另存](screens/api26/save-as.png) → [返回](screens/api26/after-preview.png)

对照 01、05–07、10 和 13，Android 8.0 上覆盖安装后，选过的图片仍出现在 28 日的票面与时间轴。点击可进入黑底单图页，顶部显示 1 / 1 与另存入口。放大后主体居中，另存到系统下载目录后字节不变。返回时图片、文字和两条时间仍在原位置，底栏不遮挡内容。本次覆盖系统文件选择器单选，较新系统多选、拍照、不同 EXIF 方向和旋转需单独验证。

[更多](screens/api26/menu.png) → [设置](screens/api26/settings.png) → [备份区域](screens/api26/backup.png) → [写入完成](screens/api26/backup-complete.png) → [导入预览](screens/api26/restore.png) → [重复合并结果](screens/api26/merged.png)

对照 16–17 和 21–25，更多菜单可直接进入设置。向下滚动可看到未加密提示和数据入口。合并前有数量、重复与冲突说明及取消选项，完成后显示实际新增 0 条。尚需覆盖 SAF 权限被收回、用户中途取消与系统异常。

## 英文深色模式下的导航

[时间轴](screens/api26/timeline-en.png) → [详情](screens/api26/detail-en.png) → [月历](screens/api26/calendar-en.png) → [单日](screens/api26/day-en.png) → [搜索](screens/api26/search-en.png)

对照 03–06 与 15。这组来自 Android 8 模拟器，原图修复版独立运行 JournalFlowTest，使用英文、深色、110% 字号和两条合成记录。月历回到时间轴后能够打开搜索，筛选框与日期范围控件可见。这组图未覆盖间歇性绘制异常，详见 [测试报告](TEST_REPORT.md#列表绘制异常)。

## 交付包实测

[月历](screens/api26/final-month.png) → [同日时间轴](screens/api26/final-rail.png) → [全屏原图](screens/api26/final-photo.png) → [单日与周条](screens/api26/final-single.png) → [键盘与检索结果](screens/api26/final-query.png) → [新建](screens/api26/final-editor.png)

以上为 4fccabf 对应签名包在 API 26 上的实截。日期页与时间轴分别显示 09:22 的合成图片和 03:51 的文字。全屏初始空黑帧后原图显示。键盘打开时正文已聚焦，发送按钮位于键盘上方，空内容按钮禁用。搜索 Lake 命中原文。未测真机过渡帧，不能据此认定流畅度通过。

## 本轮观察补充

系统三键栏最低采样对比度浅色 6.03:1、深色 14.34:1。冷打开后会先出现无标记票面，索引和照片读入再出现封面。旧系统录屏显示输入法面板有短暂空隙，虚拟机在启动阶段也出现系统 ANR。需要区分设备延迟和界面布局本身。
