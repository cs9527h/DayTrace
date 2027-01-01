package io.daytrace.app

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.setContent
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.toArgb
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import java.io.IOException

class Session : ViewModel() {
    var editing by mutableStateOf<Entry?>(null)
    var settings by mutableStateOf(false)
    var profile by mutableStateOf(false)
    var viewer by mutableStateOf<Pair<List<String>,Int>?>(null)
    var locked by mutableStateOf(true)
    var stopped:Long? = null
}

class MainActivity : FragmentActivity() {
    private val session by viewModels<Session>()
    private val guard by lazy { Guard(this) }

    private fun secure() {
        val hide = guard.hide
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(!hide)
        if (guard.secure || (hide && Build.VERSION.SDK_INT < 33) || session.locked)
            window.addFlags(FLAG_SECURE) else window.clearFlags(FLAG_SECURE)
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            session.stopped = SystemClock.elapsedRealtime()
            if (guard.enabled && guard.delay == 0) session.locked = true
            secure()
        }
        super.onStop()
    }

    override fun onStart() {
        val previous = session.stopped
        if (lockDue(guard.enabled, previous, SystemClock.elapsedRealtime(), guard.delay))
            session.locked = true
        session.stopped = null
        secure()
        super.onStart()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!guard.enabled) session.locked = false
        enableEdgeToEdge()
        secure()
        val prefs = getSharedPreferences("appearance", MODE_PRIVATE)
        val store = Store.get(applicationContext)
        setContent {
            // 首帧用 SharedPreferences 镜像，随后以事务存储为准对账
            // （旧版迁移也在此触发）；变更先落事务表再更新镜像。
            var config by remember { mutableStateOf(Appearance.fromPrefs(prefs)) }
            val scope = rememberCoroutineScope()
            LaunchedEffect(store) { config = store.appearance(); SyncScheduler.checkOnStartup(applicationContext) }
            val holder = rememberSaveableStateHolder()
            JournalTheme(config) { dark ->
                // API 26–28 draws a navigation scrim. Set its color and icon
                // brightness together when the journal overrides system night mode.
                val viewing = session.viewer != null && !session.locked
                val bar = if (viewing) android.graphics.Color.BLACK else MaterialTheme.colorScheme.surface.toArgb()
                DisposableEffect(dark, bar, viewing) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.auto(0, 0) { dark || viewing },
                        navigationBarStyle = SystemBarStyle.auto(bar, bar) { dark || viewing }
                    )
                    onDispose { }
                }
                SideEffect { secure() }
                Surface(Modifier.fillMaxSize()) {
                    if (session.locked) Unlock(guard) {
                        // A late biometric or password callback must not unlock a stopped app.
                        if (session.stopped == null && !isFinishing && !isDestroyed &&
                            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                            session.locked = false
                        }
                    }
                    else holder.SaveableStateProvider("journal") {
                        Diary(session, store, guard, config, {
                            config = it
                            scope.launch { store.setAppearance(it) }
                        }, { scope.launch { config = store.appearance() } }, ::secure)
                    }
                }
            }
        }
    }
}

@Composable
private fun Diary(
    session:Session, store:Store, guard:Guard, appearance:Appearance,
    change:(Appearance)->Unit, reload:()->Unit, privacy:()->Unit
) {
    val scope = rememberCoroutineScope()
    var failure by remember { mutableStateOf<Throwable?>(null) }
    val fail:(Throwable)->Unit = { if (it !is CancellationException) failure = it }
    var retry by remember { mutableIntStateOf(0) }
    val entries by remember(retry) { store.entries.catch { fail(it) } }.collectAsState(null)
    var draft by remember { mutableStateOf<Entry?>(null) }
    var conflict by remember { mutableStateOf(false) }
    val drafts = remember(store, scope) {
        DraftGate(scope, store::draft, { draft = it }, fail)
    }
    LaunchedEffect(retry) { drafts.read() }
    val view:(List<String>,Int)->Unit = { ids, index -> session.viewer = ids to index }
    val pages = rememberSaveableStateHolder()
    val reducedMotion = rememberReducedMotion()
    // Opening feel: content settles in with a soft fade and a barely
    // perceptible rise, once, instead of snapping on screen.
    val opening = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(entries != null) {
        if (entries != null && opening.value < 1f)
            opening.animateTo(1f, tween(420, easing = Motion.Ease))
    }
    Box(Modifier.fillMaxSize().graphicsLayer {
        alpha = opening.value
        translationY = (1f - opening.value) * 10f
    }) {
        if (entries != null) pages.SaveableStateProvider("timeline") {
            Journal(entries!!, store, appearance.calendar, draft != null,
                { time -> drafts.read {
                    if (!session.settings && !session.profile && session.editing == null && session.viewer == null)
                        session.editing = it ?: Entry(time=time)
                } },
                { entry -> drafts.read {
                    if (session.settings || session.profile || session.editing != null || session.viewer != null) return@read
                    if (it != null && it.id != entry.id) conflict = true
                    else session.editing = it ?: entry
                } },
                { session.profile = true }, view, fail)
        } else if (reducedMotion) Text(tr("加载中…", "載入中…", "Loading…"),
            Modifier.align(Alignment.Center), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        else CircularProgressIndicator(Modifier.align(Alignment.Center))
        if (entries != null) androidx.compose.animation.AnimatedVisibility(
            visible = session.profile,
            enter = if (reducedMotion) EnterTransition.None
                else slideInHorizontally(tween(Motion.Page, easing = Motion.Ease)) { it / 7 } + fadeIn(tween(Motion.State)),
            exit = if (reducedMotion) ExitTransition.None
                else slideOutHorizontally(tween(Motion.State)) { it / 8 } + fadeOut(tween(Motion.State))
        ) {
            Profile(entries!!, store, { session.profile = false },
                { session.settings = true }, fail, active = !session.settings)
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = session.settings,
            enter = if (reducedMotion) EnterTransition.None
                else slideInHorizontally(tween(Motion.Page, easing = Motion.Ease)) { it / 7 } + fadeIn(tween(Motion.State)),
            exit = if (reducedMotion) ExitTransition.None
                else slideOutHorizontally(tween(Motion.State)) { it / 8 } + fadeOut(tween(Motion.State))
        ) {
            Settings(store,guard,appearance,change,{
                session.settings = false
                reload()
                drafts.read()
            },privacy,fail)
        }
        session.editing?.let { initial ->
            Editor(initial,store,appearance.compact,
                { session.editing = null; drafts.read() },
                { session.editing = null; draft = null },view,fail,
                onOpenSyncConflicts = {
                    session.editing = null; draft = null; session.settings = true
                })
        }
        androidx.compose.animation.AnimatedVisibility(
            visible = session.viewer != null,
            enter = if (reducedMotion) EnterTransition.None
                else scaleIn(tween(Motion.Photo, easing = Motion.Ease), .92f) + fadeIn(tween(Motion.State)),
            exit = if (reducedMotion) ExitTransition.None
                else scaleOut(tween(Motion.State), .96f) + fadeOut(tween(Motion.State))
        ) {
            // Preserve only the IDs during exit. Disposal releases the image subtree.
            var previous by remember { mutableStateOf(session.viewer) }
            val target = session.viewer
            if (target != null) SideEffect { previous = target }
            (target ?: previous)?.let { Viewer(it.first,it.second,store,{ session.viewer=null },fail) }
        }
    }
    if (conflict) PaperDialog(onDismissRequest={conflict=false},
        title={ Text(tr("有一篇未完成的草稿","有一篇未完成的草稿","Unfinished draft")) },
        text={ Text(tr("先保存或放弃草稿，再编辑其他日记。","先儲存或放棄草稿，再編輯其他日記。","Save or discard the draft first.")) },
        confirmButton={TextButton({ conflict=false; session.editing=draft }) { Text(tr("继续写","繼續寫","Continue")) }})
    failure?.let { error ->
        val message = when(error) {
            is android.database.sqlite.SQLiteFullException -> tr(
                "存储空间不足，释放后重试。","儲存空間不足，釋放後再試。",
                "Storage full. Free space and retry.")
            is SecurityException -> tr("请重新选择文件以授予权限。","請重新選擇檔案以授予權限。","Re-select the file to grant access.")
            is IllegalArgumentException -> tr("请检查格式、版本与大小。","請檢查格式、版本與大小。","Check format, version and size.")
            is IOException -> tr("请检查完整性、权限与可用空间。","請檢查完整性、權限與可用空間。","Check integrity, permissions and free space.")
            else -> tr("请检查空间与数据完整性后重试。","請檢查空間與資料完整性後重試。","Check space and data integrity, then retry.")
        }
        val close = { failure=null; if(entries==null) retry++ }
        PaperDialog(onDismissRequest=close, title={Text(tr("操作未完成","操作未完成","Couldn’t finish"))},
            text={Text(message)},confirmButton={TextButton(close){Text(tr("知道了","知道了","OK"))}})
    }
}
