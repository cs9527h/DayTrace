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

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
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
    Text(name, Modifier.padding(JournalStyle.groupInsets).semantics { heading() },
        color = colors.onSurfaceVariant, style = MaterialTheme.typography.titleSmall)
    Column(Modifier.fillMaxWidth().padding(horizontal = JournalStyle.pageInset)
        .clip(JournalStyle.group).background(colors.surface)
        .border(JournalStyle.rule, colors.outlineVariant.copy(alpha = .4f), JournalStyle.group),
        content = content)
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
        .then(control).heightIn(min = JournalStyle.rowHeight)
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
            Text(name, style = MaterialTheme.typography.bodyLarge, lineHeight = 23.sp, fontWeight = FontWeight.Medium)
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
    var importPreview by mutableStateOf<Pair<Uri,ImportPreview>?>(null)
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
    val browserError = tr("无法打开浏览器","無法開啟瀏覽器","Couldn't open browser")
    val pickerError = tr("无法打开文件选择器","無法開啟檔案選擇器","Couldn't open file picker")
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
    // 清除缓存：占用统计 + 二次确认（原图/缩略图分开）。
    var cacheStats by remember { mutableStateOf<PhotoCacheStats?>(null) }
    var clearConfirm by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(revision, job.busy) {
        if (!job.busy) cacheStats = runCatching { store.photoCacheStats() }.getOrNull()
    }
    var format by rememberSaveable { mutableStateOf("zip") }
    val saved = tr("导出完成","匯出完成","Export complete")
    val verified = tr("备份完成","備份完成","Backup complete")
    val addedFormat = tr("已添加 %d 条日记","已新增 %d 篇日記","Added %d entries")
    val close = tr("关闭","關閉","Off")
    val cancel = tr("取消","取消","Cancel")
    val ok = tr("确定","確定","OK")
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
    val importSource = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if(uri!=null) job.submit { tick ->
            try {
                job.importPreview = uri to store.previewDiaryImport(uri,tick)
            } catch (e: IllegalStateException) {
                if (e.message?.contains("DayTrace backup") != true) throw e
                job.preview = uri to store.preview(uri,tick)
            }
            null
        }
    }
    fun protect(name:String,enabled:Boolean) {
        prefs.edit { putBoolean(name,enabled) }
        revision++
        privacy()
    }
    BackHandler(enabled = !tagsOpen && !syncOpen) { if (!job.busy) back() }
    LaunchedEffect(job.error) { job.error?.let { job.error=null; fail(it) } }
    // 自动备份入口已去掉：旧版开启过的定时备份一并取消。
    LaunchedEffect(Unit) {
        if (backups.getInt("days",0) != 0) {
            runCatching { store.schedule(null,0,backups.getInt("keep",7)) }
        }
    }
    val scroll = rememberSaveable(saver = ScrollState.Saver) { ScrollState(0) }
    if (tagsOpen) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).clipToBounds().enterMotion()) {
            TagManagement(store, job, { tagsOpen = false }, fail)
        }
    } else if (syncOpen && BuildConfig.SYNC_AVAILABLE) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).clipToBounds().enterMotion()) {
            SyncSettings(store, { syncOpen = false }, fail)
        }
    } else Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout)).widthIn(max = 640.dp).fillMaxSize()) {
                PreferencesHeader(tr("设置", "設定", "Settings")) { if (!job.busy) back() }
                Column(Modifier.fillMaxWidth().weight(1f).clipToBounds().verticalScroll(scroll)) {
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
                        Setting(tr("照片压缩","相片壓縮","Compress photos"),
                            tr("省空间","省空間","Saves space"),config.compact, mark = PreferenceMark.Photo) {
                            change(config.copy(compact=!config.compact))
                        }
                        Setting(tr("管理标签","管理標籤","Manage tags"), mark = PreferenceMark.Tag, divider = false) { tagsOpen = true }
                    }
                    Group(tr("隐私","隱私","Privacy")) {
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
                        Setting(tr("最近任务中隐藏","最近任務中隱藏","Hide in recent apps"),
                            if(Build.VERSION.SDK_INT<33) tr("同时禁止截图","同時禁止截圖","Also blocks screenshots") else null,
                            hide, mark = PreferenceMark.Recent, divider = false) { protect("hide",!guard.hide) }
                    }
                    Group(tr("日记数据","日記資料","Journal data")) {
                        Setting(tr("立刻备份","立刻備份","Back up now"),
                            tr("保存到文件","儲存到檔案","Save to a file"),
                            mark = PreferenceMark.Archive, enabled = !job.busy) {
                            launchSafely { destination.launch("DayTrace-${System.currentTimeMillis()}.zip") }
                        }
                        Setting(tr("导入日记","匯入日記","Import journal"),
                            tr("自动识别备份与日记文件","自動識別備份與日記檔案","Backups and journal files, detected automatically"),
                            mark = PreferenceMark.Import, enabled = !job.busy) {
                            launchSafely { importSource.launch(arrayOf("*/*")) }
                        }
                        Setting(tr("导出日记","匯出日記","Export entries"),
                            "JSON · Markdown · HTML · CSV", mark = PreferenceMark.Export,
                            divider = false, enabled = !job.busy) { formats=true }
                    }
                    Group(tr("清除缓存","清除快取","Clear cache")) {
                        val stats = cacheStats
                        Setting(
                            tr("原图缓存","原圖快取","Original photo cache"),
                            when {
                                stats == null -> tr("正在统计…","正在統計…","Measuring…")
                                stats.clearableOriginalCount > 0 -> tr(
                                    "本地 ${formatBytes(stats.originalBytes)} · 可清 ${stats.clearableOriginalCount} 张已同步原图",
                                    "本機 ${formatBytes(stats.originalBytes)} · 可清 ${stats.clearableOriginalCount} 張已同步原圖",
                                    "${formatBytes(stats.originalBytes)} on this phone · ${stats.clearableOriginalCount} synced originals can be cleared"
                                )
                                stats.remoteOnlyCount > 0 -> tr(
                                    "本地 ${formatBytes(stats.originalBytes)} · ${stats.remoteOnlyCount} 张原图只在网盘",
                                    "本機 ${formatBytes(stats.originalBytes)} · ${stats.remoteOnlyCount} 張原圖只在網盤",
                                    "${formatBytes(stats.originalBytes)} on this phone · ${stats.remoteOnlyCount} originals only in the cloud"
                                )
                                else -> tr(
                                    "本地 ${formatBytes(stats.originalBytes)} · 还没同步的原图不会清",
                                    "本機 ${formatBytes(stats.originalBytes)} · 還沒同步的原圖不會清",
                                    "${formatBytes(stats.originalBytes)} on this phone · unsynced originals are kept"
                                )
                            },
                            value = stats?.let { formatBytes(it.originalBytes) },
                            mark = PreferenceMark.Photo,
                            enabled = !job.busy && stats != null &&
                                stats.clearableOriginalCount > 0
                        ) { clearConfirm = "original" }
                        Setting(
                            tr("缩略图缓存","縮略圖快取","Thumbnail cache"),
                            tr(
                                "预览图，清除后点开图片会重新生成",
                                "預覽圖，清除後點開圖片會重新產生",
                                "Previews; regenerated when you open a photo"
                            ),
                            value = stats?.let { formatBytes(it.thumbBytes) },
                            mark = PreferenceMark.Photo,
                            divider = false,
                            enabled = !job.busy && stats != null && stats.thumbBytes > 0
                        ) { clearConfirm = "thumb" }
                    }
                    if (BuildConfig.SYNC_AVAILABLE) Group(tr("同步","同步","Sync")) {
                        Setting(tr("网盘同步","網盤同步","Cloud sync"),
                            tr("登录网盘自动同步 · 默认关闭","登入網盤自動同步 · 預設關閉","Cloud sync · Off by default"),
                            mark = PreferenceMark.Sync, divider = false) { syncOpen = true }
                    }
                    Group(tr("关于","關於","About")) {
                        Row(Modifier.fillMaxWidth().padding(start=14.dp, end=14.dp, top=17.dp, bottom=8.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            DayStamp(Modifier.size(30.dp))
                            Spacer(Modifier.width(12.dp))
                            Text("DayTrace", style = MaterialTheme.typography.titleMedium)
                            Spacer(Modifier.weight(1f))
                            Text("v${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Setting(tr("版本更新","版本更新","Releases"), mark = PreferenceMark.Release) {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, RELEASES_PAGE.toUri())
                                    .addCategory(Intent.CATEGORY_BROWSABLE))
                            } catch (_: ActivityNotFoundException) {
                                job.result = browserError
                            } catch (_: SecurityException) {
                                job.result = browserError
                            }
                        }
                    }
                    Spacer(Modifier.height(40.dp))
                }
            }
        }
    }
    if(dialog) ConfigureLock(guard,{dialog=false;revision++;privacy()},fail)
    clearConfirm?.let { kind ->
        val stats = cacheStats
        PaperDialog(
            onDismissRequest = { clearConfirm = null },
            title = {
                Text(
                    if (kind == "original") tr(
                        "清除原图缓存？", "清除原圖快取？", "Clear original photo cache?"
                    ) else tr(
                        "清除缩略图缓存？", "清除縮略圖快取？", "Clear thumbnail cache?"
                    )
                )
            },
            text = {
                Text(
                    if (kind == "original") tr(
                        "只清这台手机上已同步的原图缓存" +
                            (stats?.let { "（${it.clearableOriginalCount} 张，约 ${formatBytes(it.clearableOriginalBytes)}）" } ?: "") +
                            "。网盘里的原图和日记文字都不动，预览图保留；想看原图时点开图片重新下载。还没同步的原图不会清。",
                        "只清這台手機上已同步的原圖快取" +
                            (stats?.let { "（${it.clearableOriginalCount} 張，約 ${formatBytes(it.clearableOriginalBytes)}）" } ?: "") +
                            "。網盤裡的原圖和日記文字都不動，預覽圖保留；想看原圖時點開圖片重新下載。還沒同步的原圖不會清。",
                        "Clears only synced originals cached on this phone" +
                            (stats?.let { " (${it.clearableOriginalCount} photos, about ${formatBytes(it.clearableOriginalBytes)})" } ?: "") +
                            ". Cloud originals and diary text stay, previews stay; tap a photo to download its original again. Unsynced originals are kept."
                    ) else tr(
                        "只清这台手机上的预览图" +
                            (stats?.let { "（约 ${formatBytes(it.thumbBytes)}）" } ?: "") +
                            "。网盘和日记文字都不动；之后点开图片下载原图时会重新生成预览。",
                        "只清這台手機上的預覽圖" +
                            (stats?.let { "（約 ${formatBytes(it.thumbBytes)}）" } ?: "") +
                            "。網盤和日記文字都不動；之後點開圖片下載原圖時會重新產生預覽。",
                        "Clears only previews on this phone" +
                            (stats?.let { " (about ${formatBytes(it.thumbBytes)})" } ?: "") +
                            ". The cloud and diary text stay; previews regenerate when you open a photo."
                    )
                )
            },
            confirmButton = {
                val clearedOriginalTemplate = tr(
                    "已清除 %d 张原图缓存，释放 %s。原图还在网盘，点开图片可重新下载。",
                    "已清除 %d 張原圖快取，釋放 %s。原圖還在網盤，點開圖片可重新下載。",
                    "Cleared %d cached originals, freed %s. Originals stay in the cloud; tap a photo to download again."
                )
                val clearedThumbTemplate = tr(
                    "已清除缩略图缓存，释放 %s。",
                    "已清除縮略圖快取，釋放 %s。",
                    "Cleared thumbnail cache, freed %s."
                )
                TextButton(onClick = {
                    clearConfirm = null
                    job.submit {
                        if (kind == "original") {
                            val (count, freed) = store.clearOriginalCache()
                            clearedOriginalTemplate.format(count, formatBytes(freed))
                        } else {
                            val freed = store.clearThumbCache()
                            clearedThumbTemplate.format(formatBytes(freed))
                        }
                    }
                }) { Text(tr("清除", "清除", "Clear")) }
            },
            dismissButton = {
                TextButton(onClick = { clearConfirm = null }) { Text(cancel) }
            }
        )
    }
    if(formats) PaperDialog(onDismissRequest={formats=false},confirmButton={TextButton({formats=false}){Text(cancel)}},
        title={Text(tr("导出格式","匯出格式","Export format"))},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("JSON、CSV 不含照片。","JSON、CSV 不含相片。","JSON and CSV have no photos."),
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
    job.preview?.let { (uri,p) ->
        PaperDialog(onDismissRequest={job.preview=null},title={Text(tr("导入这份备份？","匯入這份備份？","Import this backup?"))},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("日记 ${p.entries} · 照片 ${p.photos}\n已有 ${p.duplicates} · 内容不同 ${p.conflicts} · 邮票 ${p.stamps}",
                    "日記 ${p.entries} · 相片 ${p.photos}\n已有 ${p.duplicates} · 內容不同 ${p.conflicts} · 郵票 ${p.stamps}",
                    "${p.entries} entries · ${p.photos} photos\n${p.duplicates} already here · ${p.conflicts} differ · ${p.stamps} stamps"))
                Spacer(Modifier.height(12.dp))
                Text(tr("导入前会自动备份。已有日记保留本机版本，只补缺少的邮票。日记为空时才恢复草稿和外观。","匯入前會自動備份。已有日記保留本機版本，只補缺少的郵票。草稿與外觀僅在日記為空時還原。","A backup is made first. Existing entries stay unchanged. Stamps fill only days without one. Draft and appearance restore only when the journal is empty."))
            }},confirmButton={TextButton({
                if (job.submit { tick -> addedFormat.replace("%d", store.restore(uri,p,tick).toString()) })
                    job.preview=null
            }){Text(tr("导入","匯入","Import"))}},dismissButton={TextButton({job.preview=null}){Text(cancel)}})
    }
    job.importPreview?.let { (uri,imported) ->
        val p = imported.preview
        val formatName = when (imported.format) {
            ImportFormat.LRRJ -> tr("旅人日记备份","旅人日記備份","LRRJ backup")
            ImportFormat.MARKDOWN -> "Markdown"
            ImportFormat.JSON -> "JSON"
            ImportFormat.CSV -> "CSV"
            ImportFormat.DAY_ONE -> "Day One"
            ImportFormat.JOURNEY -> "Journey"
        }
        PaperDialog(onDismissRequest={job.importPreview=null},title={Text(tr("导入日记？","匯入日記？","Import journal?"))},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(formatName, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(8.dp))
                Text(tr("日记 ${p.entries} · 照片 ${p.photos}\n已有 ${p.duplicates} · 内容不同 ${p.conflicts}",
                    "日記 ${p.entries} · 相片 ${p.photos}\n已有 ${p.duplicates} · 內容不同 ${p.conflicts}",
                    "${p.entries} entries · ${p.photos} photos\n${p.duplicates} already here · ${p.conflicts} differ"))
                if (imported.skipped > 0 || imported.missingPhotos > 0) {
                    Spacer(Modifier.height(8.dp))
                    Text(tr("跳过 ${imported.skipped} 条无法识别的记录 · 缺失照片 ${imported.missingPhotos} 张",
                        "略過 ${imported.skipped} 篇無法辨識的記錄 · 缺失相片 ${imported.missingPhotos} 張",
                        "${imported.skipped} unreadable entries skipped · ${imported.missingPhotos} photos missing"))
                }
                Spacer(Modifier.height(12.dp))
                Text(tr("导入前会自动备份。重复的日记会跳过，内容不同时保留本机版本。",
                    "已匯入過的不會重複新增，內容不同時保留本機的；匯入前會先自動備份。",
                    "Entries already imported are skipped; where entries differ, yours stay. A backup is made first."))
            }},confirmButton={TextButton({
                if (job.submit { tick -> addedFormat.replace("%d", store.importDiary(uri,imported,tick).toString()) })
                    job.importPreview=null
            }){Text(tr("导入","匯入","Import"))}},dismissButton={TextButton({job.importPreview=null}){Text(cancel)}})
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
