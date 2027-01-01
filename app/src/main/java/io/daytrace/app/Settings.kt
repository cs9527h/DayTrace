package io.daytrace.app

import android.net.Uri
import android.content.Intent
import android.content.ActivityNotFoundException
import androidx.core.net.toUri
import androidx.core.content.edit
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.*
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.drawBehind
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clip
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.*
import java.text.DateFormat
import java.util.Date

@Composable
internal fun PreferencesHeader(name: String, back: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp),
        contentAlignment = Alignment.CenterStart) {
        BackAction(back)
        Text(name, Modifier.align(Alignment.Center).padding(horizontal = 52.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

@Composable
private fun Group(name: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(name, Modifier.padding(start = 21.dp, end = 21.dp, top = 19.dp, bottom = 8.dp).semantics { heading() },
        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    Column(Modifier.fillMaxWidth().padding(horizontal = JournalStyle.pageInset)
        .clip(JournalStyle.group).background(colors.surface), content = content)
}

@Composable
private fun PreferenceSwitch(checked: Boolean) {
    val colors = MaterialTheme.colorScheme
    val fraction = animateFloatAsState(if (checked) 1f else 0f,
        tween(Motion.State, easing = Motion.Ease), label = "Setting position")
    Canvas(Modifier.size(width = 40.dp, height = 24.dp)) {
        val r = size.height / 2f
        val f = fraction.value
        val off = lerp(colors.surface, colors.onSurface, .20f)
        drawRoundRect(lerp(off, colors.primary, f), cornerRadius = CornerRadius(r))
        val knob = Offset(r + f * (size.width - size.height), r)
        drawCircle(Color.Black.copy(alpha = .10f), r - 1.5.dp.toPx(), knob + Offset(0f, .6.dp.toPx()))
        drawCircle(Color.White, r - 2.2.dp.toPx(), knob)
    }
}

@Composable
private fun Setting(
    name: String, subtitle: String? = null, checked: Boolean? = null, value: String? = null,
    mark: PreferenceMark? = null, divider: Boolean = true, enabled: Boolean = true,
    action: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val control = if (checked == null)
        Modifier.clickable(enabled = enabled, role = Role.Button, onClick = action)
        else Modifier.toggleable(checked, enabled = enabled, role = Role.Switch) { action() }
    val stack = value != null && LocalDensity.current.fontScale > 1.2f
    val edge = if (mark == null) 0.dp else 13.dp
    Row(Modifier.fillMaxWidth().graphicsLayer { alpha = if (enabled) 1f else .45f }
        .then(control).heightIn(min = 53.dp)
        .drawBehind {
            if (mark != null && divider) {
                val end = size.height - .25.dp.toPx()
                drawLine(colors.outlineVariant.copy(alpha = .65f), Offset(54.dp.toPx(), end),
                    Offset(size.width - 12.dp.toPx(), end), .5.dp.toPx())
            }
        }.padding(horizontal = edge, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (mark != null) {
            PreferenceBadge(mark)
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, lineHeight = 23.sp)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant)
            if (stack) Text(value, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        if (checked != null) PreferenceSwitch(checked)
        else {
            if (!stack && value != null) Text(value, Modifier.widthIn(max = 110.dp).padding(end = 6.dp),
                style = MaterialTheme.typography.bodyMedium, fontSize = 14.sp, color = colors.onSurfaceVariant)
            PreferenceIcon(PreferenceMark.Next, Modifier.size(15.dp))
        }
    }
}

@Composable
private fun Choice(
    title: String, values: List<String>, selected: Int,
    scales: List<Float>? = null, mark: PreferenceMark? = null, divider: Boolean = true,
    select: (Int) -> Unit
) {
    var show by rememberSaveable { mutableStateOf(false) }
    Setting(title, value = values.getOrNull(selected.coerceIn(values.indices)) ?: values.first(), mark = mark,
        divider = divider) { show = true }
    if (!show) return
    val colors = MaterialTheme.colorScheme
    val scaleFactor = LocalDensity.current.fontScale
    PaperDialog(
        onDismissRequest = { show = false },
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (mark == PreferenceMark.Theme && scaleFactor <= 1.3f) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                        values.forEachIndexed { i, label ->
                            val current = i == selected
                            Column(Modifier.weight(1f).clip(JournalStyle.field)
                                .selectable(current, role = Role.RadioButton) { show = false; select(i) }
                                .padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                                ThemeSample(i, current)
                                Spacer(Modifier.height(9.dp))
                                Text(label, color = if (current) colors.primary else colors.onSurface,
                                    style = MaterialTheme.typography.bodySmall, textAlign = TextAlign.Center)
                            }
                        }
                    }
                } else {
                    values.forEachIndexed { i, value ->
                        val active = i == selected
                        if (i > 0) HorizontalDivider(thickness = JournalStyle.rule)
                        Row(Modifier.fillMaxWidth()
                            .selectable(active, role = Role.RadioButton) { show = false; select(i) }
                            .heightIn(min = 51.dp).padding(horizontal = 3.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            val textColor = if (active) colors.primary else colors.onSurface
                            if (scales != null) {
                                // Scale from the system font, not again from the current app preference.
                                val points = 16 * scales[i] / scales[selected.coerceIn(scales.indices)]
                                Text(value, color = textColor, style = MaterialTheme.typography.labelLarge,
                                    modifier = Modifier.widthIn(min = 55.dp))
                                Text(tr("拾起时光","拾起時光","DayTrace"), Modifier.weight(1f), color = textColor,
                                    fontSize = points.sp, lineHeight = (points * 1.55f).sp)
                            } else Text(value, Modifier.weight(1f), color = textColor, style = MaterialTheme.typography.bodyLarge)
                            if (active) Ink(Glyph.Check, tr("已选", "已選", "Selected"), Modifier.size(19.dp), colors.primary)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton({ show = false }) { Text(tr("取消", "取消", "Cancel")) } }
    )
}

/** Three small renditions of the actual palette, with a split viewport for follow-system. */
@Composable
private fun ThemeSample(kind: Int, chosen: Boolean) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxWidth().aspectRatio(.74f).clip(JournalStyle.field)
        .border(if (chosen) 1.8.dp else JournalStyle.rule,
            if (chosen) colors.primary else colors.outlineVariant, JournalStyle.field)) {
        Canvas(Modifier.matchParentSize()) {
            val w = size.width
            val h = size.height
            fun page(palette: ColorScheme) {
                drawRect(palette.background)
                fun bar(x: Float, y: Float, width: Float, height: Float, ink: Color) {
                    drawRoundRect(ink, Offset(w*x,h*y), Size(w*width,h*height), CornerRadius(w*.035f))
                }
                bar(.1f,.13f,.4f,.055f,palette.onSurface)
                repeat(12) { i ->
                    val tone = when (i) {
                        1,5,11 -> palette.primary
                        2,8 -> JournalStyle.today
                        else -> lerp(palette.surface, palette.onSurface, .14f)
                    }
                    bar(.10f + i%4*.21f,.27f + i/4*.18f,.165f,.145f,tone)
                }
                bar(0f,.85f,1f,.16f,palette.surface)
                drawCircle(palette.primary, .083f*w, Offset(.5f*w,.915f*h))
            }
            page(if (kind == 2) night else light)
            if (kind == 0) clipRect(left = w/2) { page(night) }
        }
        if (chosen) Box(Modifier.align(Alignment.TopEnd).padding(5.dp).size(17.dp)
            .background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            Ink(Glyph.Check, modifier = Modifier.size(12.dp), color = colors.onPrimary)
        }
    }
}

class Transfer : ViewModel() {
    var progress by mutableIntStateOf(-1)
    var preview by mutableStateOf<Pair<Uri,Preview>?>(null)
    var lrrjPreview by mutableStateOf<Pair<Uri,Preview>?>(null)
    var result by mutableStateOf<String?>(null)
    var error by mutableStateOf<Throwable?>(null)
    val busy get() = progress >= 0

    /** False when another transfer owns the slot, so callers keep their
     *  dialog or page open instead of silently dropping the action. */
    fun submit(action:suspend ((Int)->Unit)->String?): Boolean {
        if (busy) return false
        progress = 0
        viewModelScope.launch {
            try { result = action { value -> progress = value } }
            catch (e:CancellationException) { throw e }
            catch (e:Exception) { error=e }
            finally { progress=-1 }
        }
        return true
    }
}

@Composable
fun Settings(store:Store, guard:Guard, config:Appearance, change:(Appearance)->Unit,
             back:()->Unit, privacy:()->Unit, fail:(Throwable)->Unit) {
    val job:Transfer = viewModel()
    val context = LocalContext.current
    var tagsOpen by rememberSaveable { mutableStateOf(false) }
    var syncOpen by rememberSaveable { mutableStateOf(false) }
    val browserError = tr("无法打开浏览器，请检查浏览器设置。","無法開啟瀏覽器，請檢查瀏覽器設定。","Could not open a browser. Check your browser settings.")
    val pickerError = tr("无法打开文件选择器，请检查系统文件应用。","無法開啟檔案選擇器，請檢查系統檔案應用程式。","Could not open the file picker. Check the system Files app.")
    // A missing documents provider must surface as a message, not a crash
    // or a row that appears to ignore the tap.
    fun launchSafely(block: () -> Unit) {
        if (job.busy) return
        try { block() } catch (_: ActivityNotFoundException) { job.result = pickerError }
        catch (_: SecurityException) { job.result = pickerError }
    }
    val prefs = guard.prefs
    val backups = LocalContext.current.getSharedPreferences("backups",0)
    var revision by remember { mutableIntStateOf(0) }
    var dialog by rememberSaveable { mutableStateOf(false) }
    var formats by rememberSaveable { mutableStateOf(false) }
    var format by rememberSaveable { mutableStateOf("zip") }
    var days by rememberSaveable { mutableIntStateOf(1) }
    var keep by rememberSaveable { mutableIntStateOf(backups.getInt("keep",7)) }
    var schedule by rememberSaveable { mutableStateOf(false) }
    val saved = tr("导出完成","匯出完成","Export complete")
    val verified = tr("备份已写入并校验","備份已寫入並驗證","Backup written and verified")
    val applied = tr("备份计划已更新","備份計畫已更新","Backup schedule updated")
    val restored = tr("已合并日记","已合併日記","Entries added")
    val close = tr("关闭","關閉","Off")
    val cancel = tr("取消","取消","Cancel")
    val ok = tr("确定","確定","OK")
    val weekly = tr("每周","每週","Weekly")
    val daily = tr("每天","每天","Daily")
    val destination = rememberLauncherForActivityResult(CreateDocument("application/zip")) { uri ->
        if(uri!=null) job.submit { tick ->
            store.export(uri,"zip",tick)
            store.preview(uri,tick)
            verified
        }
    }
    val textDestination = rememberLauncherForActivityResult(CreateDocument("application/octet-stream")) { uri ->
        if(uri!=null) job.submit { tick -> store.export(uri,format,tick); saved }
    }
    val source = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if(uri!=null) job.submit { tick -> job.preview = uri to store.preview(uri,tick); null }
    }
    val lrrjSource = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if(uri!=null) job.submit { tick -> job.lrrjPreview = uri to store.previewLrrj(uri,tick); null }
    }
    val tree = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if(uri!=null) job.submit { store.schedule(uri,days,keep); applied }
    }
    fun protect(name:String,enabled:Boolean) {
        prefs.edit { putBoolean(name,enabled) }
        revision++
        privacy()
    }
    BackHandler(enabled = !tagsOpen && !syncOpen) { if (!job.busy) back() }
    LaunchedEffect(job.error) { job.error?.let { job.error=null; fail(it) } }
    var license by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val scroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    Surface(Modifier.fillMaxSize().then(if (tagsOpen) Modifier.clearAndSetSemantics { } else Modifier),
        color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).widthIn(max = 640.dp).fillMaxSize()) {
                PreferencesHeader(tr("设置", "設定", "Settings")) { if (!job.busy) back() }
                val scrolled by remember(scroll) { derivedStateOf { scroll.value != 0 } }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (scrolled) .45f else 0f))
                Column(Modifier.fillMaxWidth().verticalScroll(scroll)) {
                    Group(tr("外观","外觀","Appearance")) {
                        Choice(tr("主题","主題","Theme"),listOf(tr("跟随系统","跟隨系統","System"),
                            tr("浅色","淺色","Light"),tr("深色","深色","Dark")),config.dark, mark = PreferenceMark.Theme) { change(config.copy(dark=it)) }
                        val scales = listOf(.9f,1f,1.15f,1.3f)
                        // A restored scale between presets shows its nearest
                        // preset instead of falsely claiming 90%.
                        val scaleIndex = scales.indices.minByOrNull {
                            kotlin.math.abs(scales[it] - config.scale)
                        } ?: 1
                        Choice(tr("字号","字級","Font size"),listOf("90%","100%","115%","130%"),scaleIndex,scales, PreferenceMark.Type) {
                            change(config.copy(scale=scales[it]))
                        }
                        val languages = listOf("zh-CN","zh-TW","en")
                        Choice(tr("语言","語言","Language"),listOf("简体中文","繁體中文","English"),languages.indexOf(config.language).coerceAtLeast(0), mark = PreferenceMark.Globe, divider = false) {
                            change(config.copy(language=languages[it]))
                        }
                    }
                    Group(tr("日记","日記","Journal")) {
                        Setting(tr("启动时打开月历","啟動時開啟月曆","Open calendar at startup"),checked=config.calendar, mark = PreferenceMark.Calendar) {
                            change(config.copy(calendar=!config.calendar))
                        }
                        Setting(tr("节省照片空间","節省相片空間","Compact photos"),
                            tr("开启后仅压缩新增照片，关闭时保留原图。","開啟後只壓縮新增相片，關閉時保留原圖。","Lossy compression for new photos. Off keeps originals."),config.compact, mark = PreferenceMark.Photo) {
                            change(config.copy(compact=!config.compact))
                        }
                        Setting(tr("管理标签","管理標籤","Manage tags"), mark = PreferenceMark.Tag, divider = false) { tagsOpen = true }
                    }
                    Group(tr("隐私保护","隱私保護","Privacy")) {
                        val lockEnabled = remember(guard, revision) { guard.enabled }
                        val secure = remember(guard, revision) { guard.secure }
                        val hide = remember(guard, revision) { guard.hide }
                        val biometric = remember(guard, revision) { guard.biometric }
                        val delay = remember(guard, revision) { guard.delay }
                        Setting(tr("应用锁","應用鎖","App lock"),tr("PIN 或密码","PIN 或密碼","PIN or password"),lockEnabled, mark = PreferenceMark.Lock) { dialog=true }
                        if(lockEnabled) {
                            val times = listOf(0,30,60,300)
                            Choice(tr("离开后锁定","離開後鎖定","Lock after leaving"),listOf(tr("立即","立即","Immediately"),"30 s","1 min","5 min"),
                                times.indexOf(delay).coerceAtLeast(0), mark = PreferenceMark.Timer) {
                                prefs.edit { putInt("delay",times[it]) }
                                revision++
                            }
                            if(guard.available || biometric) Setting(tr("生物识别","生物辨識","Biometrics"),checked=biometric, mark = PreferenceMark.Fingerprint) {
                                protect("biometric",!guard.biometric)
                            }
                        }
                        Setting(tr("禁止截图","禁止截圖","Block screenshots"),checked=secure, mark = PreferenceMark.Screen) { protect("secure",!guard.secure) }
                        Setting(tr("隐藏最近任务预览","隱藏最近任務預覽","Hide in recent apps"),
                            if(Build.VERSION.SDK_INT<33) tr("此系统同时禁止截图","此系統同時禁止截圖","Also blocks screenshots on this Android version") else null,
                            hide, mark = PreferenceMark.Recent, divider = false) { protect("hide",!guard.hide) }
                    }
                    Group(tr("数据与备份","資料與備份","Data & backup")) {
                        Text(tr("备份和导出均未加密。请选择可信位置，ZIP 包含回收站和草稿。","備份和匯出均未加密。請選擇可信位置，ZIP 包含回收筒和草稿。","Files are unencrypted. Choose a trusted location. ZIP includes trash and draft."),
                            style=MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 14.dp, end = 14.dp, top = 14.dp, bottom = 8.dp))
                        Setting(tr("完整备份","完整備份","Full backup"),value = "ZIP", mark = PreferenceMark.Archive,
                            enabled = !job.busy) {
                            launchSafely { destination.launch("DayTrace-${System.currentTimeMillis()}.zip") }
                        }
                        Setting(tr("预览与合并备份","預覽與合併備份","Preview & merge ZIP"), mark = PreferenceMark.Restore,
                            enabled = !job.busy) { launchSafely { source.launch(arrayOf("*/*")) } }
                        Setting(tr("导入旅人日记备份","匯入旅人日記備份","Import LRRJ backup"),
                            tr("lrrj v2 备份包；无邮票/心情字段","lrrj v2 備份包；無郵票/心情欄位","lrrj v2 package; no stamp/mood fields"),
                            mark = PreferenceMark.Restore, enabled = !job.busy) {
                            launchSafely { lrrjSource.launch(arrayOf("*/*")) }
                        }
                        Setting(tr("导出日记","匯出日記","Export entries"),"JSON · Markdown · HTML · CSV", mark = PreferenceMark.Export,
                            enabled = !job.busy) { formats=true }
                        val intact = tr("照片校验通过","相片驗證通過","All photo checks passed")
                        val broken = tr("缺失或损坏的照片","遺失或損壞的相片","Missing or damaged photos")
                        Setting(tr("检查照片完整性","檢查相片完整性","Check photo integrity"), mark = PreferenceMark.Verify,
                            enabled = !job.busy) {
                            job.submit { store.verify().let {
                                if(it.isEmpty()) intact else "$broken (${it.size})\n"+it.take(20).joinToString("\n")
                            } }
                        }
                        val active = backups.getInt("days",0)
                        val last = backups.getLong("last",0)
                        val failedLabel = tr("最近一次失败","最近一次失敗","Last run failed")
                        val noRunsLabel = tr("尚无备份","尚無備份","No runs yet")
                        val lastLabel = remember(last) {
                            if (last != 0L) DateFormat.getDateTimeInstance().format(Date(last)) else null
                        }
                        val status = if (backups.getBoolean("failed",false)) failedLabel
                            else lastLabel ?: noRunsLabel
                        Setting(tr("自动备份","自動備份","Scheduled backup"),
                            (when(active){1->daily;7->weekly;else->close})+" · "+status, mark = PreferenceMark.Schedule, divider = false,
                            enabled = !job.busy) {
                            days=if(active==7) 7 else 1
                            schedule=true
                        }
                    }
                    if (BuildConfig.SYNC_AVAILABLE) Group(tr("实验功能","實驗功能","Experimental")) {
                        Setting(tr("实验性同步","實驗性同步","Experimental sync"),
                            tr("默认关闭。加密未经独立安全审查，请勿用真实重要日记测试。","預設關閉。加密未經獨立安全審查，請勿用真實重要日記測試。","Off by default. Encryption has not had an independent security review."),
                            mark = PreferenceMark.Schedule, divider = false) { syncOpen = true }
                    }
                    Group(tr("关于拾光日记","關於拾光日記","About DayTrace")) {
                        Row(Modifier.fillMaxWidth().padding(start=14.dp, end=14.dp, top=17.dp, bottom=6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            DayStamp(Modifier.size(30.dp))
                            Spacer(Modifier.width(12.dp))
                            Text("DayTrace", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.weight(1f))
                            Text("v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(tr("本地离线版，无广告、无追踪、无自动联网。","本機離線版，無廣告、無追蹤、無自動連網。","Offline. No ads, tracking or automatic network requests."), Modifier.padding(horizontal=14.dp, vertical=5.dp),style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
                        Setting(tr("查看版本更新","檢視版本更新","View releases"),
                            tr("在浏览器打开 GitHub，手动核对正式版本。","在瀏覽器開啟 GitHub，手動核對正式版本。","Open GitHub in your browser to check stable releases."), mark = PreferenceMark.Release) {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, RELEASES_PAGE.toUri())
                                    .addCategory(Intent.CATEGORY_BROWSABLE))
                            } catch (_: ActivityNotFoundException) {
                                job.result = browserError
                            } catch (_: SecurityException) {
                                job.result = browserError
                            }
                        }
                        Setting(tr("开源许可","開源許可","Open-source licenses"),value = "Apache-2.0", mark = PreferenceMark.License, divider = false) {
                            scope.launch {
                                try {
                                    license = withContext(Dispatchers.IO) {
                                        listOf("libraries.txt","LICENSE").joinToString("\n\n") { asset ->
                                            store.context.assets.open(asset).bufferedReader().use { it.readText() }
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    fail(e)
                                }
                            }
                        }
                    }
                    Spacer(Modifier.height(40.dp))
                }
            }
        }
    }
    val reducedMotion = rememberReducedMotion()
    AnimatedVisibility(
        visible = tagsOpen,
        enter = if (reducedMotion) EnterTransition.None
            else slideInHorizontally(tween(Motion.Page, easing = Motion.Ease)) { it / 7 } +
                fadeIn(tween(Motion.Press)),
        exit = if (reducedMotion) ExitTransition.None
            else slideOutHorizontally(tween(Motion.State, easing = Motion.Ease)) { it / 7 } +
                fadeOut(tween(Motion.State))
    ) {
        TagManagement(store, job, { tagsOpen = false }, fail, active = tagsOpen)
    }
    AnimatedVisibility(
        visible = BuildConfig.SYNC_AVAILABLE && syncOpen,
        enter = if (reducedMotion) EnterTransition.None
            else slideInHorizontally(tween(Motion.Page, easing = Motion.Ease)) { it / 7 } +
                fadeIn(tween(Motion.Press)),
        exit = if (reducedMotion) ExitTransition.None
            else slideOutHorizontally(tween(Motion.State, easing = Motion.Ease)) { it / 7 } +
                fadeOut(tween(Motion.State))
    ) {
        SyncSettings(store, { syncOpen = false }, fail)
    }
    license?.let { content ->
        PaperDialog(onDismissRequest={license=null},text={
            Text(content,Modifier.verticalScroll(rememberScrollState()),style=MaterialTheme.typography.bodySmall)
        },confirmButton={TextButton({license=null}){Text(ok)}})
    }
    if(dialog) ConfigureLock(guard,{dialog=false;revision++;privacy()},fail)
    if(formats) PaperDialog(onDismissRequest={formats=false},confirmButton={TextButton({formats=false}){Text(cancel)}},
        title={Text(tr("选择格式","選擇格式","Choose format"))},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("JSON 和 CSV 不含照片文件。","JSON 和 CSV 不含相片檔案。","JSON and CSV exclude photo files."),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(8.dp))
                listOf("JSON","Markdown","HTML","CSV").zip(listOf("json","md","html","csv")).forEach { (name,ext) ->
                    HorizontalDivider(thickness = JournalStyle.rule)
                    Setting(name, value = ".$ext", enabled = !job.busy) {
                        format=ext; formats=false
                        launchSafely { textDestination.launch("DayTrace-${System.currentTimeMillis()}.$ext") }
                    }
                }
            }
        })
    if(schedule) PaperDialog(onDismissRequest={schedule=false},title={Text(tr("自动备份","自動備份","Scheduled backup"))},
        text={Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(tr("需持续读写所选目录。系统可能推迟任务，保留数量仅控制本应用创建的历史备份。","需持續讀寫所選目錄。系統可能延遲工作，保留數量僅控制本應用建立的歷史備份。","Needs persistent folder access. Android may delay runs. Retention only applies to backups created here."))
            Choice(tr("频率","頻率","Frequency"),listOf(close,daily,weekly),listOf(0,1,7).indexOf(days).coerceAtLeast(0)){days=listOf(0,1,7)[it]}
            val choices=listOf(1,3,7,14,30)
            if(days!=0) Choice(tr("保留份数","保留份數","Copies to keep"),choices.map(Int::toString),choices.indexOf(keep).coerceAtLeast(0)){keep=choices[it]}
        }},confirmButton={TextButton({
            // Keep the dialog if a transfer already owns the slot instead
            // of closing on a silently dropped action.
            if(days==0) {
                if (job.submit { store.schedule(null,0,keep); applied }) schedule=false
            } else if (!job.busy) {
                schedule=false
                launchSafely { tree.launch(null) }
            }
        }){ Text(if(days==0) close else tr("选择文件夹","選擇資料夾","Choose folder")) }},
        dismissButton={TextButton({schedule=false}) {Text(cancel)}})
    job.preview?.let { (uri,p) ->
        PaperDialog(onDismissRequest={job.preview=null},title={Text(tr("合并备份？","合併備份？","Merge backup?"))},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("日记 ${p.entries} · 照片 ${p.photos}\n重复 ${p.duplicates} · 冲突 ${p.conflicts}\n邮票 ${p.stamps} · 邮票冲突 ${p.stampConflicts}",
                    "日記 ${p.entries} · 相片 ${p.photos}\n重複 ${p.duplicates} · 衝突 ${p.conflicts}\n郵票 ${p.stamps} · 郵票衝突 ${p.stampConflicts}",
                    "${p.entries} entries · ${p.photos} photos\n${p.duplicates} duplicates · ${p.conflicts} conflicts\n${p.stamps} stamps · ${p.stampConflicts} stamp conflicts"))
                Spacer(Modifier.height(12.dp))
                Text(tr("重复和冲突将跳过，邮票只补本地缺失的日期、冲突保留本地。仅空库恢复草稿和外观设置。","重複和衝突將略過，郵票只補本地缺失的日期、衝突保留本地。僅空資料庫還原草稿和外觀設定。","Duplicates and conflicts are skipped; stamps only fill missing days and local marks win conflicts. Only an empty library receives the draft and appearance."))
            }},confirmButton={TextButton({
                if (job.submit { tick -> "$restored · ${store.restore(uri,p,tick)}" })
                    job.preview=null
            }){Text(tr("合并","合併","Merge"))}},dismissButton={TextButton({job.preview=null}){Text(cancel)}})
    }
    job.lrrjPreview?.let { (uri,p) ->
        PaperDialog(onDismissRequest={job.lrrjPreview=null},title={Text(tr("导入旅人日记？","匯入旅人日記？","Import LRRJ backup?"))},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("日记 ${p.entries} · 照片 ${p.photos}\n重复 ${p.duplicates} · 冲突 ${p.conflicts}",
                    "日記 ${p.entries} · 相片 ${p.photos}\n重複 ${p.duplicates} · 衝突 ${p.conflicts}",
                    "${p.entries} entries · ${p.photos} photos\n${p.duplicates} duplicates · ${p.conflicts} conflicts"))
                Spacer(Modifier.height(12.dp))
                Text(tr("该格式无邮票/心情/天气/标签字段，不会映射。重复导入自动跳过；导入前自动备份当前库。",
                    "該格式無郵票/心情/天氣/標籤欄位，不會映射。重複匯入自動略過；匯入前自動備份目前資料庫。",
                    "This format has no stamp/mood/weather/tag fields; none will be mapped. Re-imports are skipped; the current library is backed up first."))
            }},confirmButton={TextButton({
                if (job.submit { tick -> "$restored · ${store.importLrrj(uri,p,tick)}" })
                    job.lrrjPreview=null
            }){Text(tr("导入","匯入","Import"))}},dismissButton={TextButton({job.lrrjPreview=null}){Text(cancel)}})
    }
    if(job.busy) PaperDialog(onDismissRequest={},confirmButton=null,text={
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            LinearProgressIndicator(progress = { job.progress.coerceIn(0, 100) / 100f },
                modifier = Modifier.fillMaxWidth())
            Text("${job.progress}%", style = MaterialTheme.typography.bodyMedium)
        }
    })
    job.result?.let { result ->
        PaperDialog(onDismissRequest={job.result=null;revision++},text={Text(result,Modifier.verticalScroll(rememberScrollState()))},
            confirmButton={TextButton({job.result=null;revision++}){Text(ok)}})
    }
}

internal const val RELEASES_PAGE = "https://github.com/cs9527h/DayTrace/releases"
