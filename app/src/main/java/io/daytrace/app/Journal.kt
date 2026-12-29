package io.daytrace.app

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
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
    // A new search starts at the top. Keep the text field outside the result
    // list's composition so changing a filter never replaces the IME target.
    val subpage = if (page == Section.Search) {
        key(page, search, tag, from, to) { rememberLazyListState() }
    } else key(page) { rememberLazyListState() }
    var pendingMonth by remember { mutableStateOf<LocalDate?>(null) }
    var dayOpen by rememberSaveable { mutableStateOf(false) }
    val dayState = key(selected) { rememberLazyListState() }
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }
    val detail = remember(detailId, entries) {
        if (detailId == null) null else entries.firstOrNull { it.id == detailId && !it.deleted }
    }
    var picking by remember { mutableStateOf(false) }
    val state = when {
        dayOpen -> dayState
        page == Section.Home -> home
        page == Section.Calendar -> calendar
        else -> subpage
    }
    val main = page == Section.Home || page == Section.Calendar
    var returnTo by rememberSaveable { mutableStateOf(Section.Home) }
    fun back() {
        when {
            detail != null -> detailId = null
            dayOpen -> dayOpen = false
            else -> page = returnTo
        }
    }
    fun openDay(day: LocalDate) { selected = day; dayOpen = true }
    BackHandler(!main || dayOpen || detail != null) { back() }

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
    // Keep the browsing index alive across tabs and search. Replacing it with an
    // empty list first would clamp LazyListState and lose the reading position.
    val browsing = produceState<JournalIndex?>(null, entries) {
        val old = value
        val (next, added) = withContext(Dispatchers.Default) {
            val next = indexEntries(entries, Section.Home, today, today, ReviewPeriod.Day, "", "", null, null)
            val inserted = if (old != null && next.count == old.count + 1) {
                val known = old.days.values.asSequence().flatten().mapTo(hashSetOf()) { it.id }
                next.days.values.asSequence().flatten().firstOrNull { it.id !in known }
            } else null
            next to inserted
        }
        value = next
        if (added != null && (page == Section.Calendar || page == Section.Home)) {
            if (page == Section.Calendar || dayOpen) {
                openDay(Instant.ofEpochMilli(added.time).atZone(ZoneId.of(added.zone)).toLocalDate())
                dayState.requestScrollToItem(0)
            } else {
                val at = next.rows.indexOfFirst { it.key == added.id }
                val heading = next.rows.getOrNull(at - 1) is JournalRow.Heading
                home.requestScrollToItem(if (at <= 1) 0 else if (heading) at else at + 1)
            }
        }
    }
    val index = if (main) browsing.value else key(page) {
        val query = JournalQuery(page, selected, today, period, search, tag, from, to)
        produceState<JournalIndex?>(null, entries, query) {
            if (query.section == Section.Search && query.text.isNotBlank()) delay(100)
            value = withContext(Dispatchers.Default) { query.evaluate(entries) }
        }.value
    }
    val emptySearch = page == Section.Search && search.isBlank() && tag.isBlank() && from == null && to == null
    val days = index?.days.orEmpty()
    val rows = index?.rows.orEmpty()
    // Wait for the new tab to own its scroll state before changing position.
    LaunchedEffect(page, pendingMonth, index != null) {
        val target = pendingMonth ?: return@LaunchedEffect
        if (index == null) return@LaunchedEffect
        if (page == Section.Home) {
            timelineMonthTarget(rows, home.firstVisibleItemIndex, target)?.let { home.scrollToItem(it) }
        } else if (page == Section.Calendar) {
            calendar.scrollToItem(0)
        }
        pendingMonth = null
    }
    val visibleMonth by remember(page, home, rows, selected, today, dayOpen) {
        derivedStateOf {
            if (page == Section.Calendar || dayOpen) YearMonth.from(selected)
            else YearMonth.from(when (val row = rows.getOrNull((home.firstVisibleItemIndex - 1).coerceAtLeast(0))) {
                is JournalRow.Heading -> row.day
                is JournalRow.Record -> row.day
                null -> today
            })
        }
    }
    fun jump(month: YearMonth) {
        picking = false
        selected = month.atDay(if (month == YearMonth.from(today)) today.dayOfMonth else 1)
        if (dayOpen) return
        if (page == Section.Home) {
            val at = rows.indexOfFirst { it is JournalRow.Heading && YearMonth.from(it.day) == month }
            if (at >= 0) {
                home.requestScrollToItem(if (at == 0) 0 else at + 1)
                return
            }
            page = Section.Calendar
        }
        pendingMonth = selected
    }
    val collapsed by remember(state) { derivedStateOf { state.firstVisibleItemIndex > 0 } }
    if (picking) MonthSheet(visibleMonth, { picking = false }, ::jump)
    val motion = Modifier.pageMotion(Place(page, selected.takeIf { dayOpen }, detail != null))
    if (detail != null) {
        Box(Modifier.fillMaxSize().then(motion)) {
            DetailPage(detail, store, { back() }, { onEdit(detail) },
                { runAction { store.favorite(detail.id, !detail.favorite) } },
                { detailId = null; move(setOf(detail.id), true) }, onView)
        }
        return
    }
    val title = when (page) {
        Section.Home, Section.Calendar -> tr("拾光日记", "拾光日記", "DayTrace")
        Section.Search -> tr("搜索", "搜尋", "Search")
        Section.Favorites -> tr("收藏", "收藏", "Favorites")
        Section.Review -> tr("回顾", "回顧", "Memories")
        Section.Trash -> tr("回收站", "回收筒", "Trash")
    }
    val todayLabel = tr("今天", "今天", "Today")
    val showToday = if (dayOpen) selected != today else visibleMonth != YearMonth.from(today) || collapsed
    Scaffold(
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = if (dayOpen || page == Section.Home) MaterialTheme.colorScheme.surface else MaterialTheme.colorScheme.background,
        topBar = {
            Column(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(
                WindowInsetsSides.Top + WindowInsetsSides.Horizontal)), horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (!main || dayOpen) BackAction { back() }
                    if (!main) {
                        Text(title, Modifier.weight(1f).padding(start = 12.dp),
                            style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    } else {
                        Box(Modifier.weight(1f), contentAlignment = if (dayOpen) Alignment.Center else Alignment.CenterStart) {
                            MonthLabel(visibleMonth, dayOpen || showToday || hasDraft) { picking = true }
                        }
                        if (hasDraft && !dayOpen && !showToday) {
                            TextButton(onClick = { add(today) }) {
                                Text(tr("草稿", "草稿", "Draft"), maxLines = 1)
                            }
                        }
                        if (showToday && !dayOpen) {
                            TextButton(onClick = { jump(YearMonth.from(today)) }) { Text(todayLabel) }
                        }
                        if (dayOpen) {
                            if (showToday) TextButton(onClick = { selected = today }) { Text(todayLabel) }
                            else Spacer(Modifier.width(48.dp))
                        } else {
                            RoundAction({ returnTo = page; page = Section.Search }) {
                                SearchInk(tr("搜索", "搜尋", "Search"))
                            }
                            Box {
                                RoundAction({ menu = true }) {
                                    MoreInk(tr("更多", "更多", "More"))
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
                if (dayOpen) Box(Modifier.widthIn(max = 740.dp)) { WeekStrip(selected, today) { selected = it } }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (main && !dayOpen) JournalNav(page == Section.Calendar, hasDraft, { tab ->
                when {
                    page == tab -> state.requestScrollToItem(0)
                    tab == Section.Calendar -> {
                        if (YearMonth.from(selected) != visibleMonth) {
                            selected = visibleMonth.atDay(1)
                            pendingMonth = selected
                        }
                    }
                    else -> pendingMonth = selected
                }
                page = tab
            }) { add(today) }
        },
        floatingActionButton = {
            if (dayOpen) NewEntryButton(hasDraft) { add(selected) }
        }
    ) { padding ->
        BoxWithConstraints(Modifier.padding(padding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            // Reserve space for six rows. Switching months cannot change the baseline.
            val cell = ((maxWidth.coerceAtMost(740.dp) - 24.dp) / 7 - 4.dp).coerceIn(0.dp, 66.dp)
            val weekGap = ((maxHeight - 46.dp) / 6 - cell / .8f - 28.dp).coerceIn(4.dp, 20.dp)
            Column(Modifier.widthIn(max = 740.dp).fillMaxWidth().then(motion)) {
                if (page == Section.Search) {
                    SearchBarFields(search, { search = it }, tag, { tag = it }, index?.tags.orEmpty(),
                        from, { from = it }, to, { to = it }, today)
                }
                // Give each scroll owner its own lazy layout. Reusing one layout
                // across the pager, day and results can keep detached item layers
                // in the draw pass during rapid navigation on Android 8.
                if (dayOpen) {
                    DayList(selected, today, browsing, dayState, store, onView,
                        { detailId = it.id }, { add(selected) })
                } else key(state) {
                    LazyColumn(Modifier.fillMaxWidth(), state,
                        contentPadding = PaddingValues(bottom = 18.dp)) {
                        // Index zero remains the leading rule for month jumps.
                        if (main) item("month") { Spacer(Modifier.height(1.dp)) }
                        if (page == Section.Calendar) {
                            item("calendar") {
                                MonthGrid(selected, today, days, store, weekGap, { selected = it }, ::openDay)
                            }
                            return@LazyColumn
                        }
                        if (page == Section.Review) item("review") {
                            ReviewFields(period, { period = it }, selected, { selected = it },
                                days.size, index?.count ?: 0)
                        }
                        if (page == Section.Trash && days.isNotEmpty()) item("batch") {
                            Row(Modifier.padding(horizontal = 12.dp)) {
                                TextButton(onClick = { move(days.values.flatten().map { it.id }.toSet(), false) }) {
                                    Text(tr("全部恢复", "全部還原", "Restore all"))
                                }
                                TextButton(onClick = { purge = days.values.flatten().map { it.id }.toSet() }) {
                                    Text(tr("清空回收站", "清空回收筒", "Empty trash"), color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                        if (emptySearch) {
                            item("hint") {
                                Column(Modifier.fillMaxWidth().padding(top=68.dp),horizontalAlignment=Alignment.CenterHorizontally) {
                                    Icon(Icons.Default.Search, null,Modifier.size(36.dp),tint=MaterialTheme.colorScheme.outline)
                                    Spacer(Modifier.height(12.dp))
                                    Text(tr("输入关键词，或选择日期与标签","輸入關鍵詞，或選擇日期與標籤","Enter a word or choose a filter"),
                                        style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            return@LazyColumn
                        }
                        if (index != null && days.isEmpty()) item("empty") {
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
                                is JournalRow.Heading -> {
                                    if (page != Section.Home) DayHeading(row.day, today)
                                    else if (row !== rows.firstOrNull()) {
                                        HorizontalDivider(Modifier.padding(horizontal = 16.dp), thickness = .5.dp,
                                            color = MaterialTheme.colorScheme.outlineVariant)
                                        if (row.newMonth) MonthHeading(YearMonth.from(row.day))
                                    } else Spacer(Modifier.height(2.dp))
                                }
                                is JournalRow.Record -> {
                                    val entry = row.entry
                                    if (page == Section.Home) {
                                        RailEntry(entry, store, row.day, today,
                                            if (row.first) days[row.day].orEmpty() else emptyList(), onView,
                                            { detailId = entry.id }, { openDay(row.day) })
                                    } else EntryRow(entry, store, onView, { detailId = entry.id },
                                        { runAction { store.favorite(entry.id, !entry.favorite) } },
                                        { move(setOf(entry.id), !entry.deleted) }, { purge = setOf(entry.id) })
                                }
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

// Read the live index in the day composition itself. A calendar can be drawn
// before the first background read finishes. Do not carry an initially empty
// list through its lazy content lambda into the newly opened date.
@Composable
private fun DayList(
    date: LocalDate, today: LocalDate, browsing: State<JournalIndex?>,
    state: LazyListState, store: Store, onView: (List<String>, Int) -> Unit,
    detail: (Entry) -> Unit, add: () -> Unit
) {
    val index = browsing.value
    if (index == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val records = index.days[date].orEmpty()
    key(date) {
        LazyColumn(Modifier.fillMaxWidth(), state, contentPadding = PaddingValues(bottom = 100.dp)) {
            item("date") { DayHeader(date, records, store) }
            if (records.isEmpty()) item("blank") {
                Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                    TextButton(onClick = add) {
                        Text(tr("写下这一天", "寫下這一天", "Write about this day"))
                    }
                }
            }
            items(records, key = { it.id }) { entry ->
                RailEntry(entry, store, date, today, null, onView, { detail(entry) }, {})
            }
        }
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
    val editLabel = tr("查看日记", "檢視日記", "Read entry")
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
                RoundAction(favorite) { FavoriteInk(entry.favorite) }
            }
            Box {
                RoundAction({ menu = true }) {
                    MoreInk(tr("日记操作", "日記操作", "Entry options"),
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
        EntryBody(entry, store, onView)
    }
}

@Composable
private fun RailEntry(
    entry: Entry, store: Store, date: LocalDate, today: LocalDate, day: List<Entry>?,
    onView: (List<String>, Int) -> Unit, read: () -> Unit, openDate: () -> Unit
) {
    val color = MaterialTheme.colorScheme
    val time = remember(entry.time, entry.zone) {
        Instant.ofEpochMilli(entry.time).atZone(ZoneId.of(entry.zone)).toLocalTime().withSecond(0).withNano(0).toString()
    }
    Row(Modifier.fillMaxWidth()) {
        if (day == null) {
            Box(Modifier.widthIn(min = 60.dp).padding(horizontal = 10.dp, vertical = 16.dp)) {
                Text(time, style = MaterialTheme.typography.bodySmall, color = color.primary)
            }
        } else {
            if (day.isEmpty()) {
                Spacer(Modifier.width(JournalStyle.rail))
            } else {
                val showDay = tr("查看当天", "檢視當天", "Show day")
                Column(Modifier.width(JournalStyle.rail).clickable(onClickLabel = showDay, onClick = openDate)
                    .padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        DateNumber(date, today)
                        Text(date.dayOfWeek.getDisplayName(TextStyle.SHORT, uiLocale()), maxLines = 1,
                            style = MaterialTheme.typography.labelSmall, color = color.onSurfaceVariant)
                    }
                    Spacer(Modifier.height(4.dp))
                    Postage(date, day, store, Modifier.width(31.dp))
                }
            }
        }
        val readLabel = tr("查看日记", "檢視日記", "Read entry")
        Column(Modifier.weight(1f)
            .clickable(onClickLabel = readLabel, onClick = read).padding(start = 6.dp, top = 11.dp, end = 18.dp, bottom = 12.dp)) {
            EntryBody(entry, store, onView)
            val info = listOf(if (day != null) time else "", entry.mood, entry.weather, if (entry.favorite) "♥" else "")
                .filter(String::isNotBlank).joinToString("   ")
            if (info.isNotEmpty()) Text(info, Modifier.padding(top = 5.dp),
                style = MaterialTheme.typography.labelMedium, color = color.onSurfaceVariant)
        }
    }
}

@Composable
internal fun EntryBody(entry: Entry, store: Store, onView: (List<String>, Int) -> Unit, detail: Boolean = false) {
    Column(Modifier.fillMaxWidth()) {
        if (entry.text.isNotBlank()) {
            var limit by rememberSaveable(entry.id) { mutableIntStateOf(if (detail) 8000 else 900) }
            val end = if (limit < entry.text.length && entry.text[limit - 1].isHighSurrogate()) limit - 1 else limit
            Text(entry.text.take(end), style = MaterialTheme.typography.bodyLarge)
            if (limit < entry.text.length) {
                TextButton(onClick = { limit += 8000 }) {
                    Text(tr("展开更多", "展開更多", "Read more"))
                }
            }
        }
        if (entry.photos.isNotEmpty()) {
            if (entry.text.isNotBlank()) Spacer(Modifier.height(10.dp))
            val total = entry.photos.size
            val columns = when (total) { 1 -> 1; 2, 4 -> 2; else -> 3 }
            val tiles = entry.photos.take(6)
            tiles.chunked(columns).forEachIndexed { row, images ->
                if (row > 0) Spacer(Modifier.height(JournalStyle.photoGap))
                Row(Modifier.widthIn(max = if (detail) 680.dp else if (total == 1) 276.dp else 360.dp)
                    .fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(JournalStyle.photoGap)) {
                    images.forEachIndexed { col, id ->
                        val index = row * columns + col
                        Box(Modifier.weight(1f).aspectRatio(if (columns == 1) 1.42f else 1f)
                            .clip(RoundedCornerShape(JournalStyle.photoCorner)).clickable { onView(entry.photos, index) }) {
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
                color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium, maxLines = 3,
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
    val focusManager = LocalFocusManager.current
    OutlinedTextField(search, setSearch,
        Modifier.fillMaxWidth().padding(horizontal = JournalStyle.pageInset).focusRequester(focus),
        placeholder = {
            Text(tr("搜索日记、标签、心情…", "搜尋日記、標籤、心情…", "Search entries, tags, moods…"),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }),
        singleLine = true,
        shape = RoundedCornerShape(16.dp),
        colors=OutlinedTextFieldDefaults.colors(
            unfocusedContainerColor=MaterialTheme.colorScheme.surface,
            focusedContainerColor=MaterialTheme.colorScheme.surface,
            unfocusedBorderColor=Color.Transparent,
            focusedBorderColor=Color.Transparent
        ),
        leadingIcon = { SearchInk(null) },
        trailingIcon = {
            if (search.isNotEmpty()) IconButton(onClick = { setSearch("") }) {
                Icon(Icons.Default.Close, tr("清除", "清除", "Clear"))
            }
        })
    LaunchedEffect(Unit) { focus.requestFocus() }
    val filterColors = FilterChipDefaults.filterChipColors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
        selectedContainerColor = MaterialTheme.colorScheme.primary,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimary
    )
    LazyRow(contentPadding = PaddingValues(horizontal = JournalStyle.pageInset), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (from != null || to != null || tag.isNotBlank()) item {
            TextButton(onClick = { setFrom(null); setTo(null); setTag("") }) {
                Text(tr("重置", "重設", "Reset"))
            }
        }
        item {
            FilterChip(selected = from != null, colors = filterColors, border = null, onClick = {
                chooseDay(context, from ?: today) { date ->
                    setFrom(date)
                    if (to != null && date > to) setTo(null)
                }
            }, label = { Text(from?.toString() ?: tr("开始日期", "開始日期", "From")) })
        }
        item {
            FilterChip(selected = to != null, colors = filterColors, border = null, onClick = {
                chooseDay(context, to ?: today) { date ->
                    setTo(date)
                    if (from != null && date < from) setFrom(null)
                }
            }, label = { Text(to?.toString() ?: tr("结束日期", "結束日期", "Until")) })
        }
        items(tags) { value ->
            FilterChip(selected = tag == value, colors = filterColors, border = null, onClick = { setTag(if (tag == value) "" else value) },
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
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = JournalStyle.pageInset),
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
    Row(Modifier.padding(horizontal = JournalStyle.pageInset), verticalAlignment = Alignment.CenterVertically) {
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
