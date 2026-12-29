package io.daytrace.app

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.*

internal fun Snapshot.editableTags(): Map<String, Int> =
    entries.asSequence().filterNot { it.deleted || it.id == draft?.id }
        .flatMap { it.tagList().distinct() }.groupingBy { it }.eachCount().toSortedMap()

@Composable
internal fun TagManagement(store: Store, job: Transfer, close: () -> Unit, fail: (Throwable) -> Unit) {
    var tags by remember { mutableStateOf<Map<String, Int>?>(null) }
    var source by remember { mutableStateOf("") }
    var dest by remember { mutableStateOf("") }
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
    BackHandler { back() }
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 640.dp).fillMaxSize().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    BackAction { back() }
                    Text(name, style = MaterialTheme.typography.titleMedium)
                }
                if (source.isNotEmpty()) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Text(tr("将修改 $n 篇日记中的 #$source","將修改 $n 篇日記中的 #$source",
                            "Change #$source in $n entries"), maxLines = 3, overflow = TextOverflow.Ellipsis)
                        OutlinedTextField(dest, { dest = it }, Modifier.fillMaxWidth(), singleLine = true,
                            isError = !valid, label = { Text(tr("新标签","新標籤","New tag")) },
                            supportingText = { Text(if (valid) tr("留空仅移除标签，保留日记。",
                                "留空只移除標籤，保留日記。","Leave blank to remove only the tag.")
                                else tr("请输入单个标签","請輸入單一標籤","Enter one tag")) })
                        Button(enabled = valid && dest != source && n > 0, onClick = {
                            val old = source
                            val newName = dest
                            close()
                            job.submit { "$done · ${store.replaceTag(old, newName, n)}" }
                        }, modifier = Modifier.align(Alignment.End)) { Text(action) }
                    }
                } else if (counts == null) LinearProgressIndicator()
                else {
                    Text(tr("不含回收站及有草稿的日记。","不含回收筒及有草稿的日記。",
                        "Excludes trash and entries with drafts."), Modifier.padding(10.dp),
                        color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                    if (counts.isEmpty()) Text(tr("暂无可整理的标签","尚無可整理的標籤","No editable tags yet"))
                    LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                        items(counts.keys.toList(), key = { it }) { tag ->
                            Row(Modifier.fillMaxWidth().clickable { source = tag; dest = tag }
                                .padding(horizontal = 10.dp, vertical = 14.dp)) {
                                Text("#$tag", Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text(counts.getValue(tag).toString(), color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }
    }
}
