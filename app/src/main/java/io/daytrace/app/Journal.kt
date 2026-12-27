package io.daytrace.app

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

@Composable
fun Journal(
    entries: List<Entry>, store: Store, startCalendar: Boolean, hasDraft: Boolean,
    onNew: (Long) -> Unit, onEdit: (Entry) -> Unit, onSettings: () -> Unit,
    onView: (List<String>, Int) -> Unit, onError: (Throwable) -> Unit
) {
    val context = LocalContext.current
    var zone by remember { mutableStateOf(ZoneId.systemDefault()) }
    var today by remember { mutableStateOf(LocalDate.now(zone)) }
    LaunchedEffect(Unit) {
        while (isActive) {
            zone = ZoneId.systemDefault()
            today = LocalDate.now(zone)
            delay(30000)
        }
    }
    var page by rememberSaveable { mutableStateOf(if (startCalendar) Section.Calendar else Section.Home) }
    var selected by rememberSaveable { mutableStateOf(today) }
    var period by rememberSaveable { mutableStateOf(ReviewPeriod.Month) }
    var search by rememberSaveable { mutableStateOf("") }
    var from by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var to by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var tag by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var purge by remember { mutableStateOf<Set<String>>(emptySet()) }
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val home = rememberLazyListState()
    val calendar = rememberLazyListState()
    val subpage = key(page) { rememberLazyListState() }
    val state = when (page) {
        Section.Home -> home
        Section.Calendar -> calendar
        else -> subpage
    }
    val main = page == Section.Home || page == Section.Calendar
    var returnTo by rememberSaveable { mutableStateOf(Section.Home) }
    fun back() { page = returnTo }
    BackHandler(!main) { back() }

    val moved = tr("已移入回收站", "已移至回收筒", "Moved to trash")
    val undo = tr("撤销", "復原", "Undo")
    val restored = tr("已恢复", "已還原", "Restored")
    val removed = tr("已永久删除", "已永久刪除", "Deleted permanently")
    fun runAction(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e)
            }
        }
    }
    fun move(ids: Set<String>, trash: Boolean) {
        runAction {
            store.trash(ids, trash)
            snack.currentSnackbarData?.dismiss()
            if (trash) {
                if (snack.showSnackbar(moved, undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed)
                    store.trash(ids, false)
            } else snack.showSnackbar(restored)
        }
    }
    fun add(day: LocalDate) {
        val now = ZonedDateTime.now(zone)
        onNew(if (day == today) now.toInstant().toEpochMilli()
            else day.atTime(now.toLocalTime()).atZone(zone).toInstant().toEpochMilli())
    }
    val reviewDay = if (page == Section.Review) selected else today
    val filter = { indexEntries(entries, page, reviewDay, today, period, search, tag, from, to) }
    val index by key(page) {
        produceState<JournalIndex?>(null, entries, page, reviewDay, today, period, search, tag, from, to) {
            if (page == Section.Search && search.isNotBlank()) delay(110)
            val old = value
            val (next, added) = withContext(Dispatchers.Default) {
                val next = filter()
                val inserted = if (main && old != null && next.count == old.count + 1) {
                    val known = old.days.values.asSequence().flatten().mapTo(hashSetOf()) { it.id }
                    next.days.values.asSequence().flatten().firstOrNull { it.id !in known }
                } else null
                next to inserted
            }
            value = next
            // Reveal a saved record even when the user started writing far down the timeline.
            if (added != null) {
                if (page == Section.Calendar) {
                    selected = Instant.ofEpochMilli(added.time).atZone(ZoneId.of(added.zone)).toLocalDate()
                    state.requestScrollToItem(1)
                } else {
                    val at = next.rows.indexOfFirst { it.key == added.id }
                    val heading = next.rows.getOrNull(at - 1) is JournalRow.Heading
                    state.requestScrollToItem(if (heading) at - 1 else at.coerceAtLeast(0))
                }
            }
        }
    }
    val days = index?.days.orEmpty()
    val groups = if (page == Section.Calendar) days[selected]?.let { mapOf(selected to it) }.orEmpty() else days
    val rows = if (page == Section.Calendar) remember(groups) { timelineRows(groups) } else index?.rows.orEmpty()
    val title = when (page) {
        Section.Home, Section.Calendar -> tr("拾光日记", "拾光日記", "DayTrace")
        Section.Search -> tr("搜索", "搜尋", "Search")
        Section.Favorites -> tr("收藏", "收藏", "Favorites")
        Section.Review -> tr("回顾", "回顧", "Memories")
        Section.Trash -> tr("回收站", "回收筒", "Trash")
    }
    val todayLabel = tr("今天", "今天", "Today")
    val showToday by remember(page, state, today) {
        derivedStateOf { state.firstVisibleItemIndex > 2 || (page == Section.Calendar && selected != today) }
    }
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            BoxWithConstraints {
                val compact = maxWidth.value / LocalDensity.current.fontScale < 350f
                Row(
                    Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .padding(horizontal = 10.dp).heightIn(min = 60.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!main) IconButton(onClick = { back() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("返回", "返回", "Back"))
                    } else if (!compact) DayStamp(Modifier.padding(start = 10.dp, end = 10.dp).size(30.dp))
                    Text(title, Modifier.weight(1f).padding(start = if (compact) 6.dp else 0.dp),
                        style = if (compact) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (main) {
                        TextButton(onClick = {
                            page = if (page == Section.Calendar) Section.Home else Section.Calendar
                        }) {
                            Text(if (page == Section.Calendar) tr("时间轴", "時間軸", "Timeline")
                                else tr("日历", "月曆", "Calendar"))
                        }
                        IconButton(onClick = { returnTo = page; page = Section.Search }) {
                            Icon(Icons.Default.Search, tr("搜索", "搜尋", "Search"))
                        }
                        Box {
                            IconButton(onClick = { menu = true }) {
                                Icon(Icons.Default.MoreVert, tr("更多", "更多", "More"))
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                fun navigate(target: Section) { menu = false; returnTo = page; page = target }
                                DropdownMenuItem({ Text(tr("收藏", "收藏", "Favorites")) }, { navigate(Section.Favorites) })
                                DropdownMenuItem({ Text(tr("回顾", "回顧", "Memories")) }, { navigate(Section.Review) })
                                DropdownMenuItem({ Text(tr("回收站", "回收筒", "Trash")) }, { navigate(Section.Trash) })
                                HorizontalDivider()
                                DropdownMenuItem({ Text(tr("设置", "設定", "Settings")) }, { menu = false; onSettings() })
                            }
                        }
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
        floatingActionButton = {
            if (main) Row(verticalAlignment = Alignment.CenterVertically) {
                if (showToday) {
                    FilledTonalButton(onClick = {
                        selected = today
                        scope.launch {
                            if (page == Section.Home) {
                                var position = 0
                                for ((day, records) in days) {
                                    if (day <= today) break
                                    position += 1 + records.size
                                }
                                state.scrollToItem(if (position >= state.layoutInfo.totalItemsCount) 0 else position)
                            } else state.scrollToItem(0)
                        }
                    }) { Text(todayLabel) }
                    Spacer(Modifier.width(12.dp))
                }
                val addLabel = tr("新建日记", "新增日記", "New entry")
                val color = MaterialTheme.colorScheme.primary
                val create = { add(if (page == Section.Calendar) selected else today) }
                if (hasDraft) {
                    ExtendedFloatingActionButton(
                        onClick = create, containerColor = color,
                        icon = { Icon(Icons.Default.Edit, null) },
                        text = { Text(tr("继续草稿", "繼續草稿", "Resume draft")) }
                    )
                } else FloatingActionButton(onClick = create, containerColor = color) {
                    Icon(Icons.Default.Add, addLabel, Modifier.size(30.dp))
                }
            }
        }
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 740.dp).fillMaxWidth()) {
                if (page == Section.Search) {
                    SearchBarFields(search, { search = it }, tag, { tag = it }, index?.tags.orEmpty(),
                        from, { from = it }, to, { to = it }, today)
                }
                LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(bottom = 112.dp)) {
                    if (page == Section.Calendar && index != null) item("calendar") {
                        MonthGrid(selected, today, days, store, { selected = it }, { add(it) })
                    }
                    if (page == Section.Review) item("review") {
                        ReviewFields(period, { period = it }, selected, { selected = it },
                            days.size, index?.count ?: 0)
                    }
                    if (page == Section.Trash && groups.isNotEmpty()) item("batch") {
                        Row(Modifier.padding(horizontal = 12.dp)) {
                            TextButton(onClick = { move(groups.values.flatten().map { it.id }.toSet(), false) }) {
                                Text(tr("全部恢复", "全部還原", "Restore all"))
                            }
                            TextButton(onClick = { purge = groups.values.flatten().map { it.id }.toSet() }) {
                                Text(tr("清空回收站", "清空回收筒", "Empty trash"), color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    if (index != null && groups.isEmpty()) item("empty") {
                        Column(Modifier.fillMaxWidth().padding(top = if (page == Section.Home) 96.dp else 32.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            if (page == Section.Home) {
                                DayStamp(Modifier.size(86.dp))
                                Spacer(Modifier.height(24.dp))
                                Text(tr("拾起时光，记录日常。", "拾起時光，記錄日常。", "Little moments, kept here."),
                                    style = MaterialTheme.typography.titleMedium)
                                Spacer(Modifier.height(8.dp))
                            }
                            Text(when (page) {
                                Section.Home -> tr("轻点 ＋，写下第一篇日记", "輕點 ＋，寫下第一篇日記", "Tap + for your first entry")
                                Section.Calendar -> tr("这一天还没有记录", "這一天還沒有記錄", "No entries for this day")
                                Section.Trash -> tr("回收站是空的", "回收筒是空的", "Trash is empty")
                                else -> tr("没有找到日记", "沒有找到日記", "No matching entries")
                            }, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    items(rows, key = { it.key }, contentType = { it is JournalRow.Heading }) { row ->
                        when (row) {
                            is JournalRow.Heading -> DayHeading(row.day, today)
                            is JournalRow.Record -> {
                                val entry = row.entry
                                EntryRow(entry, store, onView, { onEdit(entry) },
                                    { runAction { store.favorite(entry.id, !entry.favorite) } },
                                    { move(setOf(entry.id), !entry.deleted) }, { purge = setOf(entry.id) })
                            }
                        }
                    }
                }
            }
        }
    }
    if (purge.isNotEmpty()) {
        AlertDialog(onDismissRequest = { purge = emptySet() },
            title = { Text(tr("永久删除 ${purge.size} 条日记？", "永久刪除 ${purge.size} 篇日記？", "Permanently delete ${purge.size} entries?")) },
            text = { Text(tr("关联的独有照片也会删除，无法撤销。", "相關的獨有相片也會刪除，無法復原。", "Unique photos will also be removed. This cannot be undone.")) },
            confirmButton = {
                TextButton(onClick = {
                    val ids = purge
                    purge = emptySet()
                    runAction {
                        store.purge(ids)
                        Toast.makeText(context, removed, Toast.LENGTH_SHORT).show()
                    }
                }) { Text(tr("永久删除", "永久刪除", "Delete forever"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { purge = emptySet() }) { Text(tr("取消", "取消", "Cancel")) } }
        )
    }
}

@Composable
private fun DayHeading(day: LocalDate, today: LocalDate) {
    val locale = uiLocale()
    val pattern = tr("uuuu 年 M 月", "uuuu 年 M 月", "MMM uuuu")
    val primary = MaterialTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 22.dp, top = 20.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(day.dayOfMonth.toString().padStart(2, '0'), fontSize = 34.sp,
            lineHeight = 42.sp, fontWeight = FontWeight.Medium, color = primary)
        Spacer(Modifier.width(10.dp))
        Column {
            val weekday = day.dayOfWeek.getDisplayName(TextStyle.FULL, locale)
            Text(if (day == today) tr("今天 · ", "今天 · ", "Today · ") + weekday else weekday,
                style = MaterialTheme.typography.labelLarge, color = primary)
            Text(day.format(DateTimeFormatter.ofPattern(pattern, locale)),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(16.dp))
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun EntryRow(
    entry: Entry, store: Store, onView: (List<String>, Int) -> Unit,
    edit: () -> Unit, favorite: () -> Unit, move: () -> Unit, purge: () -> Unit
) {
    val color = MaterialTheme.colorScheme
    val editLabel = tr("编辑", "編輯", "Edit")
    val local = remember(entry.time, entry.zone) { Instant.ofEpochMilli(entry.time).atZone(ZoneId.of(entry.zone)) }
    var menu by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()
        .clickable(enabled = !entry.deleted, onClickLabel = editLabel, onClick = edit)
        .padding(start = 22.dp, end = 22.dp, bottom = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val time = local.toLocalTime().withSecond(0).withNano(0).toString()
            Text(listOf(time, entry.mood, entry.weather).filter { it.isNotBlank() }.joinToString("   "),
                style = MaterialTheme.typography.labelLarge, color = color.onSurfaceVariant,
                modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!entry.deleted) {
                IconButton(onClick = favorite) {
                    Icon(
                        if (entry.favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        if (entry.favorite) tr("取消收藏", "取消收藏", "Remove favorite")
                        else tr("收藏", "收藏", "Favorite"),
                        Modifier.size(19.dp), tint = if (entry.favorite) color.tertiary else color.outline
                    )
                }
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, tr("日记操作", "日記操作", "Entry options"),
                        tint = color.onSurfaceVariant)
                }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    if (entry.deleted) {
                        DropdownMenuItem({ Text(tr("恢复", "還原", "Restore")) }, { menu = false; move() })
                        DropdownMenuItem({ Text(tr("永久删除", "永久刪除", "Delete forever"), color = color.error) },
                            { menu = false; purge() })
                    } else {
                        DropdownMenuItem({ Text(editLabel) }, { menu = false; edit() })
                        DropdownMenuItem({ Text(tr("移入回收站", "移至回收筒", "Move to trash")) },
                            { menu = false; move() })
                    }
                }
            }
        }
        if (entry.text.isNotBlank()) {
            var limit by rememberSaveable(entry.id) { mutableIntStateOf(900) }
            val end = if (limit < entry.text.length && entry.text[limit - 1].isHighSurrogate()) limit - 1 else limit
            Text(entry.text.take(end), style = MaterialTheme.typography.bodyLarge)
            if (limit < entry.text.length) {
                TextButton(onClick = { limit += 8000 }) {
                    Text(tr("展开更多", "展開更多", "Read more"))
                }
            }
        }
        if (entry.photos.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            val total = entry.photos.size
            val columns = when (total) { 1 -> 1; 2, 4 -> 2; else -> 3 }
            val tiles = entry.photos.take(6)
            tiles.chunked(columns).forEachIndexed { row, images ->
                if (row > 0) Spacer(Modifier.height(5.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    images.forEachIndexed { col, id ->
                        val index = row * columns + col
                        Box(Modifier.weight(1f).aspectRatio(if (columns == 1) 1.62f else 1f)
                            .clip(RoundedCornerShape(12.dp)).clickable { onView(entry.photos, index) }) {
                            Photo(store, id, Modifier.fillMaxSize())
                            if (index == 5 && total > 6) {
                                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .45f)),
                                    contentAlignment = Alignment.Center) {
                                    Text("+${total - 6}", color = Color.White, style = MaterialTheme.typography.titleLarge)
                                }
                            }
                        }
                    }
                    repeat(columns - images.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        if (entry.tags.isNotBlank()) {
            Text(entry.tagList().joinToString("   ") { "#$it" }, Modifier.padding(top = 10.dp),
                color = color.primary, style = MaterialTheme.typography.labelMedium, maxLines = 3,
                overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SearchBarFields(
    search: String, setSearch: (String) -> Unit,
    tag: String, setTag: (String) -> Unit, tags: List<String>,
    from: LocalDate?, setFrom: (LocalDate?) -> Unit, to: LocalDate?, setTo: (LocalDate?) -> Unit,
    today: LocalDate
) {
    val context = LocalContext.current
    val focus = remember { FocusRequester() }
    OutlinedTextField(search, setSearch,
        Modifier.fillMaxWidth().padding(horizontal = 18.dp).focusRequester(focus),
        placeholder = { Text(tr("搜索日记、标签、心情…", "搜尋日記、標籤、心情…", "Search entries, tags, moods…")) },
        singleLine = true,
        shape = RoundedCornerShape(18.dp),
        trailingIcon = {
            if (search.isNotEmpty()) IconButton(onClick = { setSearch("") }) {
                Icon(Icons.Default.Close, tr("清除", "清除", "Clear"))
            }
        })
    LaunchedEffect(Unit) { focus.requestFocus() }
    LazyRow(contentPadding = PaddingValues(horizontal = 18.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (from != null || to != null || tag.isNotBlank()) item {
            TextButton(onClick = { setFrom(null); setTo(null); setTag("") }) {
                Text(tr("重置", "重設", "Reset"))
            }
        }
        item {
            FilterChip(selected = from != null, onClick = {
                chooseDay(context, from ?: today) { date ->
                    setFrom(date)
                    if (to != null && date > to) setTo(null)
                }
            }, label = { Text(from?.toString() ?: tr("开始日期", "開始日期", "From")) })
        }
        item {
            FilterChip(selected = to != null, onClick = {
                chooseDay(context, to ?: today) { date ->
                    setTo(date)
                    if (from != null && date < from) setFrom(null)
                }
            }, label = { Text(to?.toString() ?: tr("结束日期", "結束日期", "Until")) })
        }
        items(tags) { value ->
            FilterChip(selected = tag == value, onClick = { setTag(if (tag == value) "" else value) },
                label = { Text("#$value", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 180.dp)) })
        }
    }
}

@Composable
private fun ReviewFields(
    period: ReviewPeriod, setPeriod: (ReviewPeriod) -> Unit, day: LocalDate, setDay: (LocalDate) -> Unit,
    days: Int, count: Int
) {
    val context = LocalContext.current
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 18.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        ReviewPeriod.entries.forEach { option ->
            FilterChip(selected = period == option, onClick = { setPeriod(option) }, label = {
                Text(when (option) {
                    ReviewPeriod.Day -> tr("按日", "按日", "Day")
                    ReviewPeriod.Month -> tr("按月", "按月", "Month")
                    ReviewPeriod.Year -> tr("按年", "按年", "Year")
                    ReviewPeriod.Anniversary -> tr("历史上的今天", "歷史上的今天", "On this day")
                    ReviewPeriod.Photos -> tr("照片", "相片", "Photos")
                })
            })
        }
    }
    Row(Modifier.padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        if (period != ReviewPeriod.Photos && period != ReviewPeriod.Anniversary) {
            TextButton(onClick = { chooseDay(context, day, setDay) }) {
                Text(when (period) {
                    ReviewPeriod.Month -> YearMonth.from(day).toString()
                    ReviewPeriod.Year -> day.year.toString()
                    else -> day.toString()
                } + " ▾")
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(tr("$days 天 · $count 条日记", "$days 天 · $count 篇日記", "$days days · $count entries"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
