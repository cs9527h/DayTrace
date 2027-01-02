package io.daytrace.app

import android.content.Context
import android.graphics.Bitmap
import androidx.core.view.drawToBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Real composables in Android's JVM test environment. No system keyboard is emulated here. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "zh-rCN-w360dp-h800dp-port-xhdpi")
class ScreenTest {
    @get:Rule val ui = createEmptyComposeRule()
    private fun await(matcher: SemanticsMatcher) {
        ui.waitUntil(20000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }
    // Overlay pages slide out over the previous page, so the old page's nodes
    // legitimately exist until the exit animation finishes.
    private fun awaitGone(matcher: SemanticsMatcher) {
        ui.waitUntil(20000) { ui.onAllNodes(matcher).fetchSemanticsNodes().isEmpty() }
    }
    private lateinit var activity: MainActivity
    private fun capture(name:String) {
        ui.waitForIdle()
        val bitmap = ui.runOnIdle { activity.window.decorView.drawToBitmap() }
        require(bitmap.width > 0 && bitmap.height > 0)
        val file = File("build/reports/screens/$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG,100,it)) }
    }

    @Test fun manageTagsFavoritesTrashAndManualReleases() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val store = Store.get(ctx)
        val picked = Entry(text = "去看海。", favorite = true, tags = "散步")
        val removed = Entry(text = "雨停了。", tags = "散步")
        runBlocking {
            store.save(picked)
            store.save(removed)
            store.trash(setOf(removed.id), true)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { screen ->
                activity = screen
                check(screen.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE == 0)
            }
            fun menu(value: String) {
                await(hasContentDescription("更多"))
                ui.onNodeWithContentDescription("更多").performClick()
                ui.onNodeWithText(value).performClick()
            }
            menu("收藏")
            await(hasText(picked.text))
            ui.onNodeWithText(removed.text).assertDoesNotExist()
            ui.onNodeWithContentDescription("更多").assertDoesNotExist()
            capture("favorites")
            ui.onNodeWithContentDescription("返回").performClick()
            menu("回收站")
            await(hasText(removed.text))
            ui.onNodeWithText(picked.text).assertDoesNotExist()
            capture("trash")
            ui.onNodeWithText("全部恢复").performClick()
            await(hasText("回收站是空的"))
            ui.onNodeWithContentDescription("返回").performClick()
            menu("个人")
            await(hasText("年度邮票墙"))
            ui.onNodeWithText("开源许可").assertDoesNotExist()
            ui.onNodeWithText("设置").performScrollTo().performClick()
            ui.onNodeWithText("管理标签").performScrollTo().performClick()
            await(hasText("#散步"))
            ui.onNodeWithText("#散步").performClick()
            ui.onNode(hasSetTextAction()).performTextReplacement("沿途")
            ui.onNodeWithText("重命名").performClick()
            await(hasText("已更新日记 · 2"))
            ui.onNodeWithText("确定").performClick()
            check(runBlocking { store.snapshot().editableTags() } == mapOf("沿途" to 2))
            ui.onNodeWithText("禁止截图").performScrollTo().performClick()
            ui.runOnIdle {
                check(activity.window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_SECURE != 0)
            }
            ui.onNodeWithText("版本更新").performScrollTo().performClick()
            val intent = org.robolectric.Shadows.shadowOf(activity).nextStartedActivity
            check(intent.action == android.content.Intent.ACTION_VIEW && intent.dataString == RELEASES_PAGE)
        }
    }

    @Test fun journalAndEditor() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ctx.getSharedPreferences("privacy",0).edit().putBoolean("hide",false).commit()
        val store = Store.get(ctx)
        val today = LocalDate.now()
        val lines = listOf("回家的路上，路灯一盏接一盏地亮了。","窗边的薄荷又长出一片新叶。","清晨去河边散步，风里已经有了秋天的味道。","读完一本小书，给朋友寄了一张明信片。","今天做了南瓜汤。")
        runBlocking {
            check(store.entries.first().isEmpty())
            for (i in 0 until minOf(today.dayOfMonth,25)) if(i % 6 != 1) {
                val day = today.withDayOfMonth(1).plusDays(i.toLong())
                val instant = day.atTime(18,10+i).atZone(ZoneId.systemDefault()).toInstant()
                store.save(Entry(time=instant.toEpochMilli(),text=lines[i%5],favorite=i%4==0,tags=if(i%3==0)"散步" else ""))
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use {
            it.onActivity { screen -> activity = screen }
            await(hasContentDescription("新建日记"))
            await(hasContentDescription("${today.withDayOfMonth(1).format(DateTimeFormatter.ofPattern("uuuu年M月d日 EEE", Locale.SIMPLIFIED_CHINESE))} · 查看当天 · 1"))
            capture("calendar")
            val months = CalendarMonths(java.time.YearMonth.from(today))
            for (step in 1L..2L) {
                val month = months.start.plusMonths(step)
                ui.onNode(hasScrollToIndexAction()).performScrollToIndex(months.index(month) + 1)
                val title = ui.onNodeWithText("${month.year}年${month.monthValue}月")
                    .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val weekday = ui.onNodeWithText("周日").fetchSemanticsNode().boundsInRoot
                check(title.bottom <= weekday.top)
                capture("month-$step")
            }
            ui.onNode(hasScrollToIndexAction()).performScrollToIndex(0)
            ui.onNodeWithContentDescription("新建日记").performClick()
            await(hasTestTag("editor.body"))
            ui.onNodeWithTag("editor.body").assertIsFocused().performTextInput("傍晚，沿着河岸走了一段。")
            capture("editor")
            ui.onNodeWithTag("editor.save").assertIsEnabled().performClick()
            // Sheet first: the typed text also matches inside the editor, so
            // awaiting it first would mask a save that never closed.
            ui.waitUntil(20_000) { ui.onAllNodesWithTag("editor.sheet").fetchSemanticsNodes().isEmpty() }
            await(hasText("傍晚，沿着河岸走了一段。"))
            await(hasContentDescription("返回"))
            capture("day")
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithContentDescription("时间轴").performClick()
            await(hasText("傍晚，沿着河岸走了一段。"))
            capture("timeline")
            val record = ui.onNodeWithText("傍晚，沿着河岸走了一段。")
            record.performClick()
            await(hasContentDescription("编辑"))
            awaitGone(hasContentDescription("时间轴"))
            ui.onAllNodesWithText("傍晚，沿着河岸走了一段。").assertCountEquals(1)
            capture("detail")
            ui.onNodeWithContentDescription("返回").performClick()
            record.performTouchInput { longClick() }
            await(hasText("移入回收站"))
            ui.onNodeWithText("分享").assertIsDisplayed()
            ui.onNodeWithText("收藏").performClick()
            awaitGone(hasText("移入回收站"))
            ui.onNodeWithContentDescription("搜索").performClick()
            await(hasText("关键词、日期或标签"))
            capture("search-empty")
            ui.onNode(hasSetTextAction()).performTextInput("河岸")
            await(hasText("傍晚，沿着河岸走了一段。"))
            ui.waitUntil(20000) { ui.onAllNodesWithText("今天做了南瓜汤。").fetchSemanticsNodes().isEmpty() }
            capture("search")
            ui.onNodeWithContentDescription("返回").performClick()
            await(hasContentDescription("时间轴"))
            await(hasContentDescription("更多"))
            ui.onNodeWithContentDescription("更多").performClick()
            ui.onNodeWithText("个人").performClick()
            await(hasText("年度邮票墙"))
            awaitGone(hasContentDescription("时间轴"))
            capture("profile")
            // 邮票墙入口整卡可点：进年度邮票墙页，返回回个人页。
            ui.onNodeWithText("年度邮票墙").performScrollTo().performClick()
            await(hasText("已收集", substring = true))
            capture("stamp-wall")
            ui.onNodeWithContentDescription("返回").performClick()
            await(hasText("年度邮票墙"))
            ui.onNodeWithText("设置").performScrollTo().performClick()
            await(hasText("主题"))
            awaitGone(hasText("年度邮票墙"))
            awaitGone(hasContentDescription("更多"))
            capture("settings")
            ui.onNodeWithText("导入日记").performScrollTo().assertIsDisplayed()
            capture("data")
            // Drive both preview dialogs with synthetic counts, without launching
            // a document picker or giving the test access to a real document.
            val summary = Preview(4, 3, 2, 1, 0, 0, "fixture", false, false)
            val uri = android.net.Uri.EMPTY
            val transfer = ui.runOnIdle { androidx.lifecycle.ViewModelProvider(activity)[Transfer::class.java] }
            ui.runOnIdle { transfer.preview = uri to summary }
            await(hasText("导入这份备份？"))
            ui.onNodeWithText("已有 2 · 内容不同 1", substring = true).assertIsDisplayed()
            ui.onNodeWithText("取消").performClick()
            awaitGone(hasText("导入这份备份？"))
            ui.runOnIdle {
                transfer.importPreview = uri to ImportPreview(ImportFormat.CSV, summary, 1, 2)
            }
            await(hasText("导入日记？"))
            ui.onNodeWithText("缺失照片 2 张", substring = true).assertIsDisplayed()
            ui.onNodeWithText("取消").performClick()
            awaitGone(hasText("导入日记？"))
            if (BuildConfig.SYNC_AVAILABLE) {
                ui.onNodeWithText("网盘同步").performScrollTo().performClick()
                await(hasText("选择网盘"))
                awaitGone(hasText("导入日记"))
                ui.onNodeWithText("OneDrive").assertIsDisplayed()
                capture("cloud")
                ui.onNodeWithText("下一步").performClick()
                await(hasText("尚未登录"))
                awaitGone(hasText("选择网盘"))
                ui.onNodeWithText("登录 Microsoft 账号").assertIsDisplayed()
                capture("cloud-login")
                ui.onNodeWithText("上一步").performScrollTo().performClick()
                awaitGone(hasText("尚未登录"))
                ui.onNodeWithContentDescription("返回").performClick()
            }
            ui.onNodeWithText("主题").performScrollTo()
            ui.onNodeWithText("主题").performClick()
            ui.onNodeWithText("深色").performClick()
            ui.onNodeWithText("字号").performClick()
            ui.onNodeWithText("115%",substring=true).performClick()
            ui.onNodeWithContentDescription("返回").performClick()
            await(hasText("年度邮票墙"))
            ui.onNodeWithContentDescription("返回").performClick()
            ui.onNodeWithContentDescription("日历").performClick()
            await(hasContentDescription("${today.withDayOfMonth(1).format(DateTimeFormatter.ofPattern("uuuu年M月d日 EEE", Locale.SIMPLIFIED_CHINESE))} · 查看当天 · ${if(today.dayOfMonth==1) 2 else 1}"))
            capture("night")
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w800dp-h360dp-land-mdpi")
    fun landscape() = adaptiveWindow("landscape")

    @Test @Config(qualifiers = "zh-rCN-sw720dp-w1024dp-h768dp-land-mdpi")
    fun tablet() = adaptiveWindow("tablet")

    private fun adaptiveWindow(name: String) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity = it }
            await(hasContentDescription("新建日记"))
            ui.onNodeWithContentDescription("新建日记").assertIsDisplayed().performClick()
            await(hasTestTag("editor.body"))
            ui.onNodeWithTag("editor.body").assertIsDisplayed().assertIsFocused().performTextInput("窗外，下起了小雨。")
            ui.onNodeWithTag("editor.save").assertIsEnabled().assertIsDisplayed()
            capture(name)
            ui.onNodeWithTag("editor.save").performClick()
            ui.waitUntil(20000) { ui.onAllNodesWithTag("editor.sheet").fetchSemanticsNodes().isEmpty() }
            await(hasText("窗外，下起了小雨。"))
            capture(name + "-day")
        }
    }

    @Test @Config(qualifiers = "zh-rCN-w320dp-h540dp-port-xhdpi")
    fun narrowEditorKeepsFocusAndText() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity = it }
            await(hasContentDescription("新建日记"))
            capture("empty")
            ui.onNodeWithContentDescription("新建日记").performClick()
            await(hasTestTag("editor.body"))
            val text = "黄昏的路上，梧桐叶落在自行车篮里。".repeat(80)
            ui.onNodeWithTag("editor.body").assertIsFocused().performTextInput(text)
            for (label in listOf("展开", "收起")) {
                ui.onNodeWithContentDescription(label).performClick()
                ui.onNodeWithTag("editor.body").assertIsFocused().assertTextEquals(text)
                ui.onNodeWithTag("editor.save").assertIsDisplayed().assertIsEnabled()
            }
            capture("narrow")
        }
    }

    @Test fun mixedDatesAndShortEntries() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = Store.get(context)
        val day = LocalDate.now()
        val lines = listOf("雨停了。", "路过花店，买了一把小雏菊。", "午后在窗边看了两页书，没过多久就睡着了。", "天台上风很大，远处有几盏灯。", "海风有一点咸。")
        runBlocking {
            lines.forEachIndexed { index, line ->
                val date = when (index) {
                    in 0..2 -> day
                    3 -> day.minusDays(1)
                    else -> day.minusMonths(1)
                }
                val instant = date.atTime(19 - index, 23).atZone(ZoneId.systemDefault()).toInstant()
                store.save(Entry(time = instant.toEpochMilli(), text = line, favorite = index == 1,
                    tags = if (index % 2 == 0) "散步" else "在家"))
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity = it }
            await(hasContentDescription("时间轴"))
            ui.onNodeWithContentDescription("时间轴").performClick()
            await(hasText(lines[0]))
            lines.take(3).forEach { ui.onNodeWithText(it).assertIsDisplayed() }
            capture("mixed")
        }
    }

    @Test @Config(qualifiers = "en-rUS-w340dp-h740dp-port-xhdpi")
    fun oneMonthTitleFollowsScrollAndKeepsItsTapTarget() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("appearance", 0).edit()
            .putBoolean("calendar", false).putString("language", "en").putFloat("scale", 1.15f).commit()
        val store = Store.get(context)
        val base = LocalDate.of(2024, 9, 12).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        runBlocking {
            repeat(18) { i -> store.save(Entry(time = base + i * 60000L, text = "Late summer, $i")) }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity = it }
            await(hasText("Late summer, 17"))
            val title = ui.onNodeWithText("September 2024", useUnmergedTree = true)
            val top = title.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top
            capture("tall-title")
            ui.onNode(hasScrollToIndexAction()).performScrollToIndex(9)
            ui.waitForIdle()
            val compact = title.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            check(compact.top < top && compact.height > 0)
            capture("reading")
            title.performTouchInput { click() }
            await(hasText("Choose month"))
            ui.onNodeWithText("Cancel").performClick()
            ui.onNodeWithContentDescription("Timeline").performClick()
            await(hasText("Late summer, 17"))
            check(title.fetchSemanticsNode().boundsInRoot.top == top)
        }
    }

    @Test fun gallery() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("appearance",0).edit().putBoolean("calendar",false).commit()
        val store = Store.get(context)
        MediaLifecycleTest().attachProvider()
        val sky = listOf(0xFF94CACA.toInt(), 0xFFF5CBA7.toInt())
        val ids = sky.mapIndexed { i, color ->
            val sample = Bitmap.createBitmap(640,480, Bitmap.Config.ARGB_8888)
            val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            android.graphics.Canvas(sample).apply {
                drawColor(color)
                paint.color = 0xFFFFEEA4.toInt()
                drawCircle(455f-i*250,167f,73f,paint)
                paint.color = 0xFF60998D.toInt()
                drawCircle(50f,860f,585f,paint)
                paint.color = 0xFF2F655F.toInt()
                drawCircle(565f,743f,445f,paint)
            }
            val file = File(context.cacheDir, "camera/scene$i.png")
            file.parentFile!!.mkdirs()
            file.outputStream().use { check(sample.compress(Bitmap.CompressFormat.PNG,100,it)) }
            val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.files",file)
            runBlocking { store.importPhoto(uri, false) }.also { check(file.delete()) }
        }
        runBlocking { store.save(Entry(text="山间的两种颜色。",photos=ids)) }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity = it }
            await(hasContentDescription("照片"))
            ui.onAllNodesWithContentDescription("照片").onLast().performClick()
            fun waitForPhoto(number: Int) {
                await(hasText("$number / 2"))
                ui.waitUntil(20_000) {
                    val frame = ui.runOnIdle { activity.window.decorView.drawToBitmap() }
                    val pixel = frame.getPixel(frame.width / 2,frame.height / 2)
                    frame.recycle()
                    pixel == sky[number - 1]
                }
            }
            waitForPhoto(2)
            capture("viewer")
            ui.onNodeWithText("2 / 2").assertIsDisplayed()
            ui.onAllNodesWithContentDescription("照片").onLast().performTouchInput { swipeRight() }
            waitForPhoto(1)
            ui.onNodeWithContentDescription("关闭").performClick()
            ui.onNodeWithText("山间的两种颜色。").assertIsDisplayed()
            capture("photos")
        }
    }
}
