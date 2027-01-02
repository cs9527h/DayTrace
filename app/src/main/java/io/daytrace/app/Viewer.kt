package io.daytrace.app

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.webkit.MimeTypeMap
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import android.widget.Toast
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

// The API 26 hardware bitmap path can crash in createBitmap for 16-bit PNGs.
// Decode bounded software bitmaps. Never transcode the original file here.
@Composable
internal fun localPhotoRequest(file: File, maxEdge: Int, retry: Int = 0): ImageRequest {
    val context = LocalContext.current
    return remember(context, file, maxEdge, retry) {
        ImageRequest.Builder(context).data(file)
            .allowHardware(false)
            .size(maxEdge)
            .build()
    }
}

// Bounded in-memory aspect cache so list photos keep their width on return.
private val aspectCache = mutableMapOf<String, Float>()

@Composable
fun Photo(store: Store, id: String, modifier: Modifier, keepAspect: Boolean = false) {
    var attempt by remember(id) { mutableIntStateOf(0) }
    var fallback by remember(id) { mutableStateOf(false) }
    var failed by remember(id) { mutableStateOf(false) }
    var aspect by remember(id) { mutableFloatStateOf(aspectCache[id] ?: 1f) }
    val frame = if (keepAspect) modifier.layout { child, bounds ->
        val width = (bounds.maxHeight * aspect).roundToInt().coerceIn(bounds.minWidth, bounds.maxWidth)
        val height = (width / aspect).roundToInt().coerceIn(bounds.minHeight, bounds.maxHeight)
        val image = child.measure(androidx.compose.ui.unit.Constraints.fixed(width, height))
        layout(width, height) { image.placeRelative(0, 0) }
    } else modifier
    Box(frame.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
        // 缩略图被清且原图在网盘：显示占位，点开在查看器里下载。
        val previewMissing = remember(id, attempt) {
            !store.thumb(id).isFile && !store.file(id).isFile
        }
        if (previewMissing) {
            Ink(
                Glyph.Photo,
                tr("预览已清除，点开下载", "預覽已清除，點開下載", "Preview cleared · Tap to download"),
                Modifier.size(26.dp),
                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .55f)
            )
        } else if (failed) {
            TextButton(onClick = { fallback = false; failed = false; attempt++ }) {
                Text(tr("加载失败 · 重试", "載入失敗 · 重試", "Unavailable · Retry"))
            }
        } else {
            key(id, attempt, fallback) {
                AsyncImage(
                    model = localPhotoRequest(if (fallback) store.file(id) else store.thumb(id), 480, attempt),
                    contentDescription = tr("照片", "相片", "Photo"),
                    contentScale = if (keepAspect) ContentScale.Fit else ContentScale.Crop,
                    onSuccess = {
                        val image = it.result.drawable
                        if (image.intrinsicWidth > 0 && image.intrinsicHeight > 0) {
                            val ratio = image.intrinsicWidth.toFloat() / image.intrinsicHeight
                            // Evict oldest entries only. Clearing the whole
                            // cache made every visible single photo jump
                            // width on its next decode.
                            while (aspectCache.size >= 512 && id !in aspectCache) {
                                aspectCache.remove(aspectCache.keys.first())
                            }
                            aspectCache[id] = ratio
                            if (keepAspect) aspect = ratio
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                    onError = { if (fallback) failed = true else fallback = true }
                )
            }
        }
    }
}

@Composable
fun Viewer(
    ids: List<String>, index: Int, store: Store, onBack: () -> Unit, onError: (Throwable) -> Unit
) {
    BackHandler(onBack = onBack)
    if (ids.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val pager = key(ids, index) { rememberPagerState(index.coerceIn(ids.indices)) { ids.size } }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var pending by rememberSaveable { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    // 原图下载状态按照片记：下载中集合 + 已下载集合（触发重组切原图）。
    var downloading by remember { mutableStateOf<Set<String>>(emptySet()) }
    var downloaded by remember { mutableStateOf<Set<String>>(emptySet()) }
    val saved = tr("已保存到相册", "已儲存到相簿", "Saved to gallery")
    val downloadFailed = tr(
        "原图下载失败，检查网络和网盘后再试",
        "原圖下載失敗，檢查網路和網盤後再試",
        "Couldn't download the original. Check your connection and cloud."
    )
    // 旧系统（Android 9 以下）相册写入需存储权限，本应用不申请，
    // 回退系统另存选择器；新系统保存到相册不跳任何外部应用。
    val destination = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val uri = result.data?.data
        val id = pending
        pending = null
        if (result.resultCode == Activity.RESULT_OK && uri != null && id != null) {
            saving = true
            scope.launch {
                try {
                    withContext(NonCancellable) { store.savePhotoCopy(id, uri) }
                    Toast.makeText(context, saved, Toast.LENGTH_SHORT).show()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    onError(e)
                } finally {
                    saving = false
                }
            }
        }
    }

    fun downloadOriginal(id: String, thenSave: Boolean = false) {
        if (id in downloading) return
        downloading = downloading + id
        scope.launch {
            try {
                withContext(NonCancellable) {
                    SyncRunner.fetchOriginal(context, id)
                }
                downloaded = downloaded + id
                if (thenSave) saveToGallery(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(context, downloadFailed, Toast.LENGTH_LONG).show()
            } finally {
                downloading = downloading - id
            }
        }
    }

    fun saveToGallery(id: String) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                val done = withContext(NonCancellable) {
                    store.savePhotoToGallery(id)
                }
                if (done) {
                    Toast.makeText(context, saved, Toast.LENGTH_SHORT).show()
                } else {
                    // 旧系统回退另存选择器。
                    pending = id
                    val mime = withContext(Dispatchers.IO) {
                        val bounds = BitmapFactory.Options().apply {
                            inJustDecodeBounds = true
                        }
                        BitmapFactory.decodeFile(store.file(id).path, bounds)
                        bounds.outMimeType ?: throw IOException("Unreadable image")
                    }
                    val ext = MimeTypeMap.getSingleton()
                        .getExtensionFromMimeType(mime) ?: "img"
                    destination.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = mime
                        putExtra(Intent.EXTRA_TITLE, "DayTrace-${id.take(8)}.$ext")
                    })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            } finally {
                saving = false
            }
        }
    }

    var controls by rememberSaveable(ids, index) { mutableStateOf(true) }
    val reducedMotion = rememberReducedMotion()
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(state = pager, pageSpacing = 10.dp, modifier = Modifier.fillMaxSize()) { page ->
            val id = ids[page]
            val hasOriginal = id in downloaded || store.originalPresent(id)
            if (hasOriginal) {
                ZoomPhoto(store, id, page == pager.settledPage) { controls = !controls }
            } else {
                // 仅预览：全屏看缩略图，点按钮下载原图再看高清。
                PreviewPhoto(
                    store = store,
                    id = id,
                    downloading = id in downloading,
                    toggle = { controls = !controls },
                    download = { downloadOriginal(id) }
                )
            }
        }
        AnimatedVisibility(controls,
            enter = if (reducedMotion) EnterTransition.None else fadeIn(tween(Motion.State)),
            exit = if (reducedMotion) ExitTransition.None else fadeOut(tween(Motion.State))) {
            Row(
                Modifier.fillMaxWidth().background(Brush.verticalGradient(
                    listOf(Color.Black.copy(alpha = .55f), Color.Transparent)))
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Top))
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) {
                    Ink(Glyph.Close, tr("关闭", "關閉", "Close"), color = Color.White)
                }
                Text("${pager.currentPage + 1} / ${ids.size}", Modifier.weight(1f), color = Color.White,
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium)
                val currentId = ids[pager.currentPage]
                IconButton(
                    enabled = pending == null && !saving && currentId !in downloading,
                    onClick = {
                        // 保存到相册：原图不在本地先下载再保存，全程应用内。
                        if (store.originalPresent(currentId)) saveToGallery(currentId)
                        else downloadOriginal(currentId, thenSave = true)
                    }
                ) {
                    if ((saving || currentId in downloading) && !reducedMotion) {
                        CircularProgressIndicator(
                            Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp
                        )
                    } else {
                        Ink(
                            Glyph.Save,
                            tr("保存到相册", "儲存到相簿", "Save to gallery"),
                            color = Color.White.copy(alpha = if (saving) .45f else 1f)
                        )
                    }
                }
            }
        }
    }
}

/** 仅预览页：缩略图全屏 + 下载原图按钮，不跳外部应用。 */
@Composable
private fun PreviewPhoto(
    store: Store,
    id: String,
    downloading: Boolean,
    toggle: () -> Unit,
    download: () -> Unit
) {
    val reducedMotion = rememberReducedMotion()
    Box(
        Modifier.fillMaxSize()
            .pointerInput(id) { detectTapGestures(onTap = { toggle() }) },
        contentAlignment = Alignment.Center
    ) {
        if (store.thumb(id).isFile) {
            AsyncImage(
                model = localPhotoRequest(store.thumb(id), 960),
                contentDescription = tr("照片预览", "相片預覽", "Photo preview"),
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit
            )
        } else {
            Ink(
                Glyph.Photo,
                tr("照片预览", "相片預覽", "Photo preview"),
                Modifier.size(44.dp),
                Color.White.copy(alpha = .5f)
            )
        }
        Column(
            Modifier.align(Alignment.BottomCenter)
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(
                        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
                    )
                )
                .padding(bottom = 36.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                tr(
                    "原图在网盘里，本地只有预览",
                    "原圖在網盤裡，本機只有預覽",
                    "Original is in the cloud; only a preview is on this phone"
                ),
                color = Color.White.copy(alpha = .85f),
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 32.dp)
            )
            Button(
                onClick = download,
                enabled = !downloading,
                modifier = Modifier.heightIn(min = 48.dp)
            ) {
                if (downloading && !reducedMotion) {
                    CircularProgressIndicator(
                        Modifier.size(18.dp),
                        color = MaterialTheme.colorScheme.onPrimary,
                        strokeWidth = 2.dp
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(tr("正在下载原图…", "正在下載原圖…", "Downloading original…"))
                } else {
                    Ink(
                        Glyph.Save, null, Modifier.size(19.dp),
                        MaterialTheme.colorScheme.onPrimary
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(tr("下载原图", "下載原圖", "Download original"))
                }
            }
        }
    }
}

@Composable
private fun ZoomPhoto(store: Store, id: String, current: Boolean, toggle: () -> Unit) {
    val tap by rememberUpdatedState(toggle)
    val reducedMotion = rememberReducedMotion()
    val zoomScope = rememberCoroutineScope()
    var zoomJob by remember(id, current) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    DisposableEffect(id, current) { onDispose { zoomJob?.cancel() } }
    var scale by remember(id, current) { mutableFloatStateOf(1f) }
    var pan by remember(id, current) { mutableStateOf(Offset.Zero) }
    var bounds by remember(id) { mutableStateOf(IntSize.Zero) }
    var ratio by remember(id) { mutableFloatStateOf(1f) }
    var failed by remember(id) { mutableStateOf(false) }
    var attempt by remember(id) { mutableIntStateOf(0) }

    fun zoom(by: Float, pivot: Offset, delta: Offset) {
        val next = (scale * by).coerceIn(1f, 6f)
        val w = bounds.width.toFloat()
        val h = bounds.height.toFloat()
        val maxX = ((minOf(w, h * ratio) * next - w) / 2).coerceAtLeast(0f)
        val maxY = ((minOf(h, w / ratio) * next - h) / 2).coerceAtLeast(0f)
        val point = pivot - Offset(w / 2, h / 2)
        val desired = point + (pan - point) * (next / scale) + delta
        pan = Offset(desired.x.coerceIn(-maxX, maxX), desired.y.coerceIn(-maxY, maxY))
        scale = next
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (failed) {
            Button(onClick = { failed = false; attempt++ }) {
                Text(tr("照片无法加载，重试", "相片無法載入，重試", "Can't load photo · Retry"))
            }
        } else key(id, attempt) {
            val maxEdge = if (Runtime.getRuntime().maxMemory() < 200_000_000) 1536 else 2560
            val request = localPhotoRequest(store.file(id), maxEdge, attempt)
            var loaded by remember { mutableStateOf(false) }
            if (!loaded) AsyncImage(model = localPhotoRequest(store.thumb(id), 480), contentDescription = null,
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            AsyncImage(
                model = request, contentDescription = tr("照片", "相片", "Photo"),
                modifier = Modifier.fillMaxSize()
                    .onSizeChanged { bounds = it }
                    .pointerInput(id, current, reducedMotion) {
                        detectTapGestures(onTap = { tap() }, onDoubleTap = { pivot ->
                            zoomJob?.cancel()
                            val target = if (scale > 1f) 1f else 2.5f
                            if (reducedMotion) zoom(target / scale, pivot, Offset.Zero)
                            else zoomJob = zoomScope.launch {
                                androidx.compose.animation.core.animate(scale, target,
                                    animationSpec = androidx.compose.animation.core.tween(Motion.Photo, easing = Motion.Ease)
                                ) { value, _ -> zoom(value / scale, pivot, Offset.Zero) }
                            }
                        })
                    }
                    .pointerInput(id, current) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            zoomJob?.cancel()
                            do {
                                val event = awaitPointerEvent()
                                if (event.changes.size > 1 || scale > 1f) {
                                    val center = event.calculateCentroid(useCurrent = false)
                                    if (center != Offset.Unspecified) {
                                        zoom(event.calculateZoom(), center, event.calculatePan())
                                        event.changes.forEach { if (it.pressed && it.previousPressed) it.consume() }
                                    }
                                }
                            } while (event.changes.any { it.pressed })
                        }
                    }
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = pan.x
                        translationY = pan.y
                    },
                contentScale = ContentScale.Fit,
                onSuccess = {
                    loaded = true
                    val image = it.result.drawable
                    if (image.intrinsicWidth > 0 && image.intrinsicHeight > 0)
                        ratio = image.intrinsicWidth.toFloat() / image.intrinsicHeight
                },
                onError = { failed = true }
            )
        }
    }
}
