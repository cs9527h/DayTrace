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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.material.icons.filled.Check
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
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun Group(name: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 17.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.semantics { heading() },
            color = colors.primary, style = MaterialTheme.typography.labelMedium,
            fontSize = 13.sp, letterSpacing = 0.6.sp, fontWeight = FontWeight.SemiBold)
        HorizontalDivider(Modifier.weight(1f).padding(start = 12.dp),
            color = colors.outlineVariant.copy(alpha = .52f), thickness = .75.dp)
    }
    Column(Modifier.fillMaxWidth(), content = content)
}

@Composable
private fun PreferenceSwitch(checked: Boolean) {
    val colors = MaterialTheme.colorScheme
    val fraction by animateFloatAsState(if (checked) 1f else 0f,
        tween(Motion.State, easing = Motion.Ease), label = "Setting position")
    // The whole row has the switch role. This drawing has no secondary tap target.
    Canvas(Modifier.size(width = 38.dp, height = 23.dp)) {
        val r = size.height / 2f
        val track = lerp(colors.outline, colors.primary, fraction)
        drawRoundRect(track, cornerRadius = androidx.compose.ui.geometry.CornerRadius(r))
        drawCircle(lerp(colors.surface, colors.onPrimary, fraction), r - 3.dp.toPx(),
            Offset(r + fraction * (size.width - size.height), r))
    }
}

@Composable
private fun Setting(
    name: String, subtitle: String? = null, checked: Boolean? = null, value: String? = null,
    mark: PreferenceMark? = null, action: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val control = if (checked == null) Modifier.clickable(role = Role.Button, onClick = action)
        else Modifier.toggleable(checked, role = Role.Switch) { action() }
    val stack = value != null && LocalDensity.current.fontScale > 1.2f
    Row(Modifier.fillMaxWidth().then(control).heightIn(min = 52.dp)
        .padding(horizontal = if (mark == null) 0.dp else 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (mark != null) {
            PreferenceIcon(mark)
            Spacer(Modifier.width(14.dp))
        }
        Column(Modifier.weight(1f).padding(end = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, fontSize = 16.sp, lineHeight = 22.sp)
            if (subtitle != null) Text(subtitle, style = MaterialTheme.typography.bodySmall,
                lineHeight = 18.sp, color = colors.onSurfaceVariant)
            if (stack) Text(value, style = MaterialTheme.typography.bodyMedium,
                color = colors.primary)
        }
        if (checked != null) PreferenceSwitch(checked)
        else {
            if (!stack && value != null) Text(value, Modifier.widthIn(max = 112.dp).padding(end = 7.dp),
                style = MaterialTheme.typography.bodyMedium, fontSize = 14.sp, color = colors.onSurfaceVariant)
            PreferenceIcon(PreferenceMark.Next, Modifier.size(16.dp))
        }
    }
}

@Composable
private fun Choice(
    title: String, values: List<String>, selected: Int,
    scales: List<Float>? = null, mark: PreferenceMark? = null, select: (Int) -> Unit
) {
    var show by rememberSaveable { mutableStateOf(false) }
    Setting(title, value = values.getOrNull(selected) ?: values.first(), mark = mark) { show = true }
    if (!show) return
    val colors = MaterialTheme.colorScheme
    AlertDialog(
        onDismissRequest = { show = false }, shape = RoundedCornerShape(20.dp),
        containerColor = colors.surface, tonalElevation = 0.dp,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                values.forEachIndexed { i, value ->
                    val active = i == selected
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                        .background(if (active) colors.primary.copy(alpha = .08f) else colors.surface)
                        .selectable(active, role = Role.RadioButton) { show = false; select(i) }
                        .heightIn(min = 50.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        val sample = if (scales == null) value
                            else value + "   " + tr("拾起时光", "拾起時光", "DayTrace")
                        Text(sample, Modifier.weight(1f), color = if (active) colors.primary else colors.onSurface,
                            fontSize = (16 * (scales?.get(i) ?: 1f)).sp)
                        if (active) Icon(Icons.Default.Check, tr("已选", "已選", "Selected"),
                            Modifier.size(19.dp), tint = colors.primary)
                    }
                }
            }
        },
        confirmButton = { TextButton({ show = false }) { Text(tr("取消", "取消", "Cancel")) } }
    )
}

class Transfer : ViewModel() {
    var progress by mutableIntStateOf(-1)
    var preview by mutableStateOf<Pair<Uri,Preview>?>(null)
    var result by mutableStateOf<String?>(null)
    var error by mutableStateOf<Throwable?>(null)
    val busy get() = progress >= 0

    fun submit(action:suspend ((Int)->Unit)->String?) {
        if (busy) return
        progress = 0
        viewModelScope.launch {
            try { result = action { value -> progress = value } }
            catch (e:CancellationException) { throw e }
            catch (e:Exception) { error=e }
            finally { progress=-1 }
        }
    }
}

@Composable
fun Settings(store:Store, guard:Guard, config:Appearance, change:(Appearance)->Unit,
             back:()->Unit, privacy:()->Unit, fail:(Throwable)->Unit) {
    val job:Transfer = viewModel()
    val context = LocalContext.current
    var tagsOpen by rememberSaveable { mutableStateOf(false) }
    val browserError = tr("无法打开浏览器，请检查浏览器设置。","無法開啟瀏覽器，請檢查瀏覽器設定。","Could not open a browser. Check your browser settings.")
    val prefs = guard.prefs
    val backups = LocalContext.current.getSharedPreferences("backups",0)
    var revision by remember { mutableIntStateOf(0) }
    var dialog by remember { mutableStateOf(false) }
    var formats by remember { mutableStateOf(false) }
    var format by rememberSaveable { mutableStateOf("zip") }
    var days by rememberSaveable { mutableIntStateOf(1) }
    var keep by rememberSaveable { mutableIntStateOf(backups.getInt("keep",7)) }
    var schedule by remember { mutableStateOf(false) }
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
    val tree = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if(uri!=null) job.submit { store.schedule(uri,days,keep); applied }
    }
    fun protect(name:String,enabled:Boolean) {
        prefs.edit { putBoolean(name,enabled) }
        revision++
        privacy()
    }
    BackHandler(enabled = !tagsOpen) { if (!job.busy) back() }
    LaunchedEffect(job.error) { job.error?.let { job.error=null; fail(it) } }
    var license by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    Surface(Modifier.fillMaxSize().then(if (tagsOpen) Modifier.clearAndSetSemantics { } else Modifier),
        color = MaterialTheme.colorScheme.surface) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.safeDrawingPadding().widthIn(max = 640.dp).fillMaxSize()) {
                PreferencesHeader(tr("设置", "設定", "Settings")) { if (!job.busy) back() }
                val scrolled by remember(scroll) { derivedStateOf { scroll.value != 0 } }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (scrolled) .45f else 0f))
                Column(Modifier.fillMaxWidth().verticalScroll(scroll)) {
                    Group(tr("外观与记录","外觀與記錄","Appearance & writing")) {
                        Choice(tr("主题","主題","Theme"),listOf(tr("跟随系统","跟隨系統","System"),
                            tr("浅色","淺色","Light"),tr("深色","深色","Dark")),config.dark, mark = PreferenceMark.Theme) { change(config.copy(dark=it)) }
                        val scales = listOf(.9f,1f,1.15f,1.3f)
                        Choice(tr("字号","字級","Font size"),listOf("90%","100%","115%","130%"),scales.indexOf(config.scale),scales, PreferenceMark.Type) {
                            change(config.copy(scale=scales[it]))
                        }
                        val languages = listOf("zh-CN","zh-TW","en")
                        Choice("语言 · Language",listOf("简体中文","繁體中文","English"),languages.indexOf(config.language), mark = PreferenceMark.Globe) {
                            change(config.copy(language=languages[it]))
                        }
                        Setting(tr("启动时打开月历","啟動時開啟月曆","Open calendar at startup"),checked=config.calendar, mark = PreferenceMark.Calendar) {
                            change(config.copy(calendar=!config.calendar))
                        }
                        Setting(tr("节省照片空间","節省相片空間","Compact photos"),
                            tr("仅对新照片有损压缩，关闭时保留原文件。","僅對新相片有損壓縮，關閉時保留原檔。","Lossy compression for new photos. Off keeps originals."),config.compact, mark = PreferenceMark.Photo) {
                            change(config.copy(compact=!config.compact))
                        }
                    }
                    Group(tr("日记整理","日記整理","Organization")) {
                        Setting(tr("管理标签","管理標籤","Manage tags"),
                            tr("批量重命名、合并或移除","批次重新命名、合併或移除","Rename, merge or remove across entries"), mark = PreferenceMark.Tag) { tagsOpen = true }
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
                                times.indexOf(delay), mark = PreferenceMark.Timer) {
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
                            hide, mark = PreferenceMark.Recent) { protect("hide",!guard.hide) }
                    }
                    Group(tr("数据与备份","資料與備份","Data & backup")) {
                        Text(tr("备份和导出均未加密。请选择可信位置，ZIP 包含回收站和草稿。","備份和匯出均未加密。請選擇可信位置，ZIP 包含回收筒和草稿。","Files are unencrypted. Choose a trusted location. ZIP includes trash and draft."),
                            style=MaterialTheme.typography.bodySmall,color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp))
                        Setting(tr("完整备份","完整備份","Full backup"),"ZIP", mark = PreferenceMark.Archive) {
                            destination.launch("DayTrace-${System.currentTimeMillis()}.zip")
                        }
                        Setting(tr("预览与合并备份","預覽與合併備份","Preview & merge ZIP"), mark = PreferenceMark.Restore) { source.launch(arrayOf("*/*")) }
                        Setting(tr("导出日记","匯出日記","Export entries"),"JSON · Markdown · HTML · CSV", mark = PreferenceMark.Export) { formats=true }
                        val intact = tr("照片校验通过","相片驗證通過","All photo checks passed")
                        val broken = tr("缺失或损坏的照片","遺失或損壞的相片","Missing or damaged photos")
                        Setting(tr("检查照片完整性","檢查相片完整性","Check photo integrity"), mark = PreferenceMark.Verify) {
                            job.submit { store.verify().let {
                                if(it.isEmpty()) intact else "$broken (${it.size})\n"+it.take(20).joinToString("\n")
                            } }
                        }
                        val active = backups.getInt("days",0)
                        val last = backups.getLong("last",0)
                        val status = if (backups.getBoolean("failed",false)) tr("最近一次失败","最近一次失敗","Last run failed")
                            else if(last!=0L) DateFormat.getDateTimeInstance().format(Date(last)) else tr("尚无备份","尚無備份","No runs yet")
                        Setting(tr("自动备份","自動備份","Scheduled backup"),
                            (when(active){1->daily;7->weekly;else->close})+" · "+status, mark = PreferenceMark.Schedule) {
                            days=if(active==7) 7 else 1
                            schedule=true
                        }
                    }
                    Group(tr("关于拾光日记","關於拾光日記","About DayTrace")) {
                        Text("DayTrace  ${BuildConfig.VERSION_NAME}  ·  Apache-2.0",Modifier.padding(start=20.dp, end=20.dp, top=10.dp, bottom=5.dp), fontWeight=FontWeight.SemiBold)
                        Text(tr("本地离线版，无广告、无追踪、无自动联网。","本機離線版，無廣告、無追蹤、無自動連網。","Offline. No ads, tracking or automatic network requests."), Modifier.padding(horizontal=20.dp, vertical=3.dp),style=MaterialTheme.typography.bodySmall, color=MaterialTheme.colorScheme.onSurfaceVariant)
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
                        Setting(tr("开源许可","開源許可","Open-source licenses"),"Apache-2.0", mark = PreferenceMark.License) {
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
    AnimatedVisibility(
        visible = tagsOpen,
        enter = slideInHorizontally(tween(Motion.Page, easing = Motion.Ease)) { it / 7 } +
            fadeIn(tween(Motion.Press)),
        exit = slideOutHorizontally(tween(Motion.State, easing = Motion.Ease)) { it / 7 } +
            fadeOut(tween(Motion.State))
    ) {
        TagManagement(store, job, { tagsOpen = false }, fail, active = tagsOpen)
    }
    license?.let { content ->
        AlertDialog(onDismissRequest={license=null},text={
            Text(content,Modifier.verticalScroll(rememberScrollState()),style=MaterialTheme.typography.bodySmall)
        },confirmButton={TextButton({license=null}){Text(ok)}})
    }
    if(dialog) ConfigureLock(guard,{dialog=false;revision++;privacy()},fail)
    if(formats) AlertDialog(onDismissRequest={formats=false},confirmButton={TextButton({formats=false}){Text(cancel)}},
        title={Text(tr("选择格式","選擇格式","Choose format"))},text={
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("JSON 和 CSV 不含照片文件。","JSON 和 CSV 不含相片檔案。","JSON and CSV exclude photo files."))
                listOf("JSON","Markdown","HTML","CSV").zip(listOf("json","md","html","csv")).forEach { (name,ext) ->
                    Setting(name) { format=ext; formats=false; textDestination.launch("DayTrace-${System.currentTimeMillis()}.$ext") }
                }
            }
        })
    if(schedule) AlertDialog(onDismissRequest={schedule=false},title={Text(tr("自动备份","自動備份","Scheduled backup"))},
        text={Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(tr("需持续读写所选目录。系统可能推迟任务，保留数量仅控制本应用创建的历史备份。","需持續讀寫所選目錄。系統可能延遲工作，保留數量僅控制本應用建立的歷史備份。","Needs persistent folder access. Android may delay runs. Retention only applies to backups created here."))
            Choice(tr("频率","頻率","Frequency"),listOf(close,daily,weekly),listOf(0,1,7).indexOf(days)){days=listOf(0,1,7)[it]}
            val choices=listOf(1,3,7,14,30)
            if(days!=0) Choice(tr("保留份数","保留份數","Copies to keep"),choices.map(Int::toString),choices.indexOf(keep)){keep=choices[it]}
        }},confirmButton={TextButton({
            schedule=false
            if(days==0) job.submit { store.schedule(null,0,keep); applied } else tree.launch(null)
        }){ Text(if(days==0) close else tr("选择文件夹","選擇資料夾","Choose folder")) }},
        dismissButton={TextButton({schedule=false}) {Text(cancel)}})
    job.preview?.let { (uri,p) ->
        AlertDialog(onDismissRequest={job.preview=null},title={Text(tr("合并备份？","合併備份？","Merge backup?"))},
            text={Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("日记 ${p.entries} · 照片 ${p.photos}\n重复 ${p.duplicates} · 冲突 ${p.conflicts}",
                    "日記 ${p.entries} · 相片 ${p.photos}\n重複 ${p.duplicates} · 衝突 ${p.conflicts}",
                    "${p.entries} entries · ${p.photos} photos\n${p.duplicates} duplicates · ${p.conflicts} conflicts"))
                Text(tr("重复和冲突将跳过。仅空库恢复草稿和外观设置。","重複和衝突將略過。僅空資料庫還原草稿和外觀設定。","Duplicates and conflicts are skipped. Only an empty library receives the draft and appearance."))
            }},confirmButton={TextButton({
                job.preview=null
                job.submit { tick -> "$restored · ${store.restore(uri,p,tick)}" }
            }){Text(tr("合并","合併","Merge"))}},dismissButton={TextButton({job.preview=null}){Text(cancel)}})
    }
    if(job.busy) AlertDialog(onDismissRequest={},confirmButton={},text={
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            LinearProgressIndicator(progress = { job.progress.coerceIn(0, 100) / 100f },
                modifier = Modifier.fillMaxWidth())
            Text("${job.progress}%", style = MaterialTheme.typography.bodyMedium)
        }
    })
    job.result?.let { result ->
        AlertDialog(onDismissRequest={job.result=null;revision++},text={Text(result,Modifier.verticalScroll(rememberScrollState()))},
            confirmButton={TextButton({job.result=null;revision++}){Text(ok)}})
    }
}

internal const val RELEASES_PAGE = "https://github.com/cs9527h/DayTrace/releases"
