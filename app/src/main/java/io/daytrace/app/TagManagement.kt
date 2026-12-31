package io.daytrace.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal fun Snapshot.editableTags(): Map<String, Int> =
    entries.asSequence().filterNot { it.deleted || it.id == draft?.id }
        .flatMap { it.tagList().distinct() }.groupingBy { it }.eachCount().toSortedMap()

@Composable
internal fun TagManagement(
    store: Store, job: Transfer, close: () -> Unit, fail: (Throwable) -> Unit, active: Boolean = true
) {
    var tags by remember { mutableStateOf<Map<String, Int>?>(null) }
    var source by rememberSaveable { mutableStateOf("") }
    var dest by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(store) {
        try { tags = withContext(Dispatchers.Default) { store.snapshot().editableTags() } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { close(); fail(e) }
    }
    val counts = tags
    val n = counts?.get(source) ?: 0
    val valid = dest.isEmpty() || (dest.isNotBlank() && !dest.contains(Regex("[，,＃#\\s]")))
    val done = tr("已更新日记","已更新日記","Entries updated")
    val name = tr("管理标签","管理標籤","Manage tags")
    val action = when {
        dest.isEmpty() -> tr("移除标签","移除標籤","Remove tag")
        counts?.containsKey(dest) == true && dest != source -> tr("合并标签","合併標籤","Merge tags")
        else -> tr("重命名","重新命名","Rename")
    }
    // Keep list and input in the activity window. Changing the intrinsic
    // height of a dialog during IME negotiation can leave layout unsettled.
    fun back() {
        if (source.isEmpty()) close() else { source = ""; dest = "" }
    }
    BackHandler(enabled = active) { back() }
    val list = rememberLazyListState()
    val colors = MaterialTheme.colorScheme
    val reducedMotion = rememberReducedMotion()
    val overlay = if (active) Modifier else Modifier.clearAndSetSemantics {}
    Surface(overlay.fillMaxSize(), color = colors.background) {
        Box(Modifier.safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
                PreferencesHeader(name) { if (active) back() }
                HorizontalDivider(color = colors.outlineVariant.copy(alpha = .45f))
                if (source.isNotEmpty()) {
                    // Move only this layer. The editor and IME have a stable height contract.
                    val entrance = remember { Animatable(if (reducedMotion) 1f else 0f) }
                    LaunchedEffect(entrance) {
                        if (reducedMotion) entrance.snapTo(1f)
                        else entrance.animateTo(1f, tween(Motion.State, easing = Motion.Ease))
                    }
                    Column(Modifier.graphicsLayer {
                        translationX = (1f - entrance.value) * 18.dp.toPx()
                        alpha = .55f + entrance.value * .45f
                    }.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 22.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PreferenceBadge(PreferenceMark.Tag)
                            Spacer(Modifier.width(12.dp))
                            Text(tr("将修改 $n 篇日记中的 #$source","將修改 $n 篇日記中的 #$source",
                                "Change #$source in $n entries"), maxLines = 3,
                                style = MaterialTheme.typography.bodyMedium, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedTextField(dest, { dest = it }, Modifier.fillMaxWidth(), singleLine = true,
                            shape = JournalStyle.field,
                            isError = !valid, label = { Text(tr("新标签","新標籤","New tag")) },
                            supportingText = { Text(if (valid) tr("留空仅移除标签，保留日记。",
                                "留空只移除標籤，保留日記。","Leave blank to remove only the tag.")
                                else tr("请输入单个标签","請輸入單一標籤","Enter one tag")) })
                        Button(enabled = active && valid && dest != source && n > 0 && !job.busy, onClick = {
                            val old = source
                            val newName = dest
                            // Close only once the transfer slot accepts the
                            // work; a busy slot used to drop it silently.
                            if (job.submit { "$done · ${store.replaceTag(old, newName, n)}" }) close()
                        }, colors = ButtonDefaults.buttonColors(
                            containerColor = if (dest.isEmpty()) colors.error else colors.primary,
                            contentColor = if (dest.isEmpty()) colors.onError else colors.onPrimary
                        ), shape = JournalStyle.field,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(action) }
                    }
                } else if (counts == null) {
                    if (reducedMotion) Text(
                        tr("加载中…", "載入中…", "Loading…"),
                        Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    else LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                else {
                    Text(tr("不含回收站及有草稿的日记。","不含回收筒及有草稿的日記。",
                        "Excludes trash and entries with drafts."),
                        Modifier.padding(horizontal = 20.dp, vertical = 14.dp),
                        color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    if (counts.isEmpty()) {
                        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 50.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(16.dp)) {
                            Box(Modifier.size(64.dp).background(colors.primaryContainer, CircleShape),
                                contentAlignment = Alignment.Center) {
                                PreferenceIcon(PreferenceMark.Tag, Modifier.size(32.dp))
                            }
                            Text(tr("暂无可整理的标签","尚無可整理的標籤","No editable tags yet"),
                                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                        }
                    } else {
                        val tagNames = counts.keys.toList()
                        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)
                            .padding(horizontal = JournalStyle.pageInset).clip(JournalStyle.group)
                            .background(colors.surface), state = list) {
                            itemsIndexed(tagNames, key = { _, tag -> tag }) { index, tag ->
                                Column {
                                    Row(Modifier.fillMaxWidth()
                                        .clickable(enabled = active, role = Role.Button) { source = tag; dest = tag }
                                        .heightIn(min = 53.dp).padding(horizontal = 13.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        PreferenceBadge(PreferenceMark.Tag)
                                        Spacer(Modifier.width(12.dp))
                                        Text("#$tag", Modifier.weight(1f), maxLines = 2,
                                            style = MaterialTheme.typography.bodyLarge, overflow = TextOverflow.Ellipsis)
                                        Text(counts.getValue(tag).toString(), Modifier.padding(horizontal = 8.dp),
                                            style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                                        PreferenceIcon(PreferenceMark.Next, Modifier.size(15.dp))
                                    }
                                    if (index < tagNames.lastIndex) HorizontalDivider(
                                        Modifier.padding(start = 54.dp, end = 12.dp),
                                        thickness = JournalStyle.rule,
                                        color = colors.outlineVariant.copy(alpha = .65f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
