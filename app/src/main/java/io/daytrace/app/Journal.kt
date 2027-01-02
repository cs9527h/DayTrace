package io.daytrace.app

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.shadow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun Journal(
    entries: List<Entry>, store: Store, startCalendar: Boolean, hasDraft: Boolean,
    onNew: (Long) -> Unit, onEdit: (Entry) -> Unit, onProfile: () -> Unit,
    onView: (List<String>, Int) -> Unit, onError: (Throwable) -> Unit, visible: Boolean = true,
    pendingDay: LocalDate? = null, onPendingDayConsumed: () -> Unit = {}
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
    var reviewDay by rememberSaveable { mutableStateOf(today) }
    var searchFocusRequested by rememberSaveable { mutableStateOf(false) }
    var marked by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var period by rememberSaveable { mutableStateOf(ReviewPeriod.Month) }
    var search by rememberSaveable { mutableStateOf("") }
    var from by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var to by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var tag by rememberSaveable { mutableStateOf("") }
    var menu by rememberSaveable { mutableStateOf(false) }
    var purge by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    val scope = rememberCoroutineScope()
    val snack = remember { SnackbarHostState() }
    val home = rememberLazyListState()
    val floor = YearMonth.from(today)
    // 日历默认从当前月起、向上划不到过去；点顶栏年月选到范围外
    // （如去年）时起点挪到那一年年初，过去年份可选可看。
    var calendarStartText by rememberSaveable(floor) { mutableStateOf(floor.toString()) }
    val calendarStart = remember(calendarStartText) { YearMonth.parse(calendarStartText) }
    val months = remember(calendarStart) { CalendarMonths(calendarStart) }
    val calendar = key(calendarStart) { rememberLazyListState() }
    var restoreRow by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    LaunchedEffect(calendar) {
        restoreRow?.let { (row, offset) ->
            calendar.scrollToItem(row, offset)
            restoreRow = null
        }
    }
    // A new search starts at the top. Keep the text field outside the result
    // list's composition so changing a filter never replaces the IME target.
    val subpage = if (page == Section.Search) {
        key(page, search, tag, from, to) { rememberLazyListState() }
    } else key(page) { rememberLazyListState() }
    var pendingMonth by remember { mutableStateOf<LocalDate?>(null) }
    var pendingAnimate by remember { mutableStateOf(false) }
    // 从邮票墙点入单日：覆盖页退出本身就是转场，单日页不再叠一层滑入；
    // 返回也回到邮票墙，不把人扔回日历。
    var dayFromProfile by rememberSaveable { mutableStateOf(false) }
    var dayOpen by rememberSaveable { mutableStateOf(false) }
    val dayState = key(selected) { rememberLazyListState() }
    var detailId by rememberSaveable { mutableStateOf<String?>(null) }
    val detail = remember(detailId, entries) {
        if (detailId == null) null else entries.firstOrNull { it.id == detailId && !it.deleted }
    }
    var picking by rememberSaveable { mutableStateOf(false) }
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
            dayOpen -> {
                if (dayFromProfile) { dayFromProfile = false; onProfile() }
                dayOpen = false
            }
            else -> page = returnTo
        }
    }
    fun openDay(day: LocalDate) { dayFromProfile = false; selected = day; marked = day; dayOpen = true }
    // 邮票墙跳当天：个人页关闭后在此打开单日页，只消费一次。
    LaunchedEffect(pendingDay) {
        if (pendingDay != null) {
            detailId = null
            selected = pendingDay; marked = pendingDay; dayFromProfile = true; dayOpen = true
            onPendingDayConsumed()
        }
    }
    BackHandler(visible && (!main || dayOpen || detail != null)) { back() }
    LaunchedEffect(page) { if (page != Section.Search) searchFocusRequested = false }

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
            // The write itself must survive rotation; only the snackbar
            // (and its undo offer) belongs to this composition.
            withContext(NonCancellable) { store.trash(ids, trash) }
            snack.currentSnackbarData?.dismiss()
            if (trash) {
                if (snack.showSnackbar(moved, undo, duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed)
                    withContext(NonCancellable) { store.trash(ids, false) }
            } else snack.showSnackbar(restored)
        }
    }
    fun add(day: LocalDate) {
        val now = ZonedDateTime.now(zone)
        onNew(if (day == today) now.toInstant().toEpochMilli()
            else day.atTime(now.toLocalTime()).atZone(zone).toInstant().toEpochMilli())
    }
    fun toggleFavorite(entry: Entry) {
        runAction { withContext(NonCancellable) { store.favorite(entry.id, !entry.favorite) } }
    }
    val shareTitle = tr("分享日记", "分享日記", "Share entry")
    val shareFailed = tr("无法分享", "無法分享", "Couldn't share")
    fun share(entry: Entry) = shareEntry(context, store, entry, shareTitle, shareFailed)
    // Keep the browsing index alive across tabs and search. Replacing it with an
    // empty list first would clamp LazyListState and lose the reading position.
    // A small journal can be grouped by date before the first composition. Never
    // expose a tappable empty date while a large initial index is still loading.
    fun buildIndex() = indexEntries(entries, Section.Home, today, today, ReviewPeriod.Day, "", "", null, null)
    val ready = remember(entries) { if (entries.size <= 64) buildIndex() else null }
    val browsing = produceState<JournalIndex?>(ready, entries) {
        val old = value
        if (ready != null && old === ready) return@produceState
        val (next, added) = withContext(Dispatchers.Default) {
            val next = ready ?: buildIndex()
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
        val query = JournalQuery(page, if (page == Section.Review) reviewDay else selected,
            today, period, search, tag, from, to)
        produceState<JournalIndex?>(null, entries, query) {
            if (query.section == Section.Search && query.text.isNotBlank()) delay(100)
            value = withContext(Dispatchers.Default) { query.evaluate(entries) }
        }.value
    }
    val emptySearch = page == Section.Search && search.isBlank() && tag.isBlank() && from == null && to == null
    val days = index?.days.orEmpty()
    val rows = index?.rows.orEmpty()
    // Leave the index alive to locate a newly saved entry, but dispose all page content.
    if (!visible || (main && index == null)) return
    // Wait for the new tab to own its scroll state before changing position.
    // 滑远后点底栏同页签：平滑滚回原位。距离太远时先跳到近处
    // 再滑完最后一段，既看得见滑动、又不慢慢爬几百行。
    suspend fun returnTo(state: LazyListState, target: Int) {
        val distance = target - state.firstVisibleItemIndex
        if (!pendingAnimate) {
            state.scrollToItem(target); return
        }
        if (kotlin.math.abs(distance) > 12) {
            state.scrollToItem(target - if (distance > 0) 8 else -8)
        }
        state.animateScrollToItem(target)
    }
    LaunchedEffect(page, pendingMonth, calendarStart, index != null) {
        val target = pendingMonth ?: return@LaunchedEffect
        if (index == null) return@LaunchedEffect
        if (page == Section.Home) {
            timelineMonthTarget(rows, home.firstVisibleItemIndex, target)?.let { returnTo(home, it) }
        } else if (page == Section.Calendar) {
            val month = YearMonth.from(target)
            if (!months.contains(month)) {
                // 选了过去/远未来年份：先把日历起点挪到那一年年初，
                // 重组后本 effect 以新起点再跑，pendingMonth 不清。
                calendarStartText = (if (month == floor) floor else calendarStartFor(month)).toString()
                return@LaunchedEffect
            }
            returnTo(calendar, months.index(month))
            if (month == floor && calendarStart != floor) calendarStartText = floor.toString()
        }
        pendingMonth = null
        pendingAnimate = false
    }
    val visibleMonth by remember(page, home, calendar, months, rows, selected, today, dayOpen) {
        derivedStateOf {
            if (dayOpen) YearMonth.from(selected)
            else if (page == Section.Calendar) months.monthAt(calendar.firstVisibleItemIndex)
            else YearMonth.from(when (val row = rows.getOrNull((home.firstVisibleItemIndex - 1).coerceAtLeast(0))) {
                is JournalRow.Heading -> row.day
                is JournalRow.Record -> row.day
                null -> today
            })
        }
    }
    // 从年份选择进入历史后，一旦滚回本月，恢复正常下限。
    LaunchedEffect(calendar, page, pendingMonth, floor) {
        if (page == Section.Calendar && pendingMonth == null && calendarStart < floor && months.contains(floor)) {
            snapshotFlow { calendar.isScrollInProgress to calendar.firstVisibleItemIndex }.collect { (moving, row) ->
                if (!moving && row >= months.index(floor)) {
                    restoreRow = (row - months.index(floor)) to calendar.firstVisibleItemScrollOffset
                    calendarStartText = floor.toString()
                }
            }
        }
    }
    fun jump(month: YearMonth) {
        picking = false
        selected = month.atDay(if (month == YearMonth.from(today)) today.dayOfMonth else 1)
        if (dayOpen) { marked = selected; return }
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
    if (picking) MonthSheet(visibleMonth, { picking = false }, ::jump)
    val motion = Modifier.pageMotion(Place(page, selected.takeIf { dayOpen }, detail != null), instant = dayOpen && dayFromProfile && detail == null)
    if (detail != null) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).clipToBounds().then(motion)) {
            DetailPage(detail, store, { back() }, { onEdit(detail) },
                { runAction { withContext(NonCancellable) { store.favorite(detail.id, !detail.favorite) } } },
                { detailId = null; move(setOf(detail.id), true) }, onView, { share(detail) })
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
    // Only the search field and results follow the keyboard.
    val stableInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout)
    val journalInsets = if (page == Section.Search) WindowInsets.safeDrawing else stableInsets
    val paper = MaterialTheme.colorScheme
    val homeBackdrop = if (main && !dayOpen) paper.background else paper.surface
    // 整页一起滑入（顶栏/底栏随页走），不透明底在动画层外，
    // 内容真淡入且无旧页透叠残影。
    Box(Modifier.fillMaxSize().background(homeBackdrop).clipToBounds().then(motion)) {
    Scaffold(
        contentWindowInsets = journalInsets,
        containerColor = homeBackdrop,
        topBar = {
            // 顶栏单层不透明并裁剪：滚动内容只从其下方经过，
            // 月份标题/星期栏/日期不再透叠到顶栏上。
            Column(Modifier.fillMaxWidth().background(homeBackdrop).clipToBounds().windowInsetsPadding(stableInsets.only(
                WindowInsetsSides.Top + WindowInsetsSides.Horizontal)), horizontalAlignment = Alignment.CenterHorizontally) {
                if (dayOpen) {
                    Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(horizontal = 10.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        BackAction { back() }
                        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                            MonthLabel(visibleMonth) { picking = true }
                        }
                        Spacer(Modifier.width(48.dp))
                    }
                    Box(Modifier.widthIn(max = 740.dp)) { WeekStrip(selected, today, ::openDay) }
                } else if (main) {
                    Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(horizontal = 10.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.weight(1f)) {
                            MonthMasthead(visibleMonth, state, page == Section.Home) { picking = true }
                        }
                        if (hasDraft) {
                            TextButton(onClick = { add(today) }) { Text(tr("草稿", "草稿", "Draft"), maxLines = 1) }
                        }
                        RoundAction({ returnTo = page; page = Section.Search }) {
                            SearchInk(tr("搜索", "搜尋", "Search"))
                        }
                        Box {
                            RoundAction({ menu = true }) { MoreInk(tr("更多", "更多", "More")) }
                            PaperMenu(menu, { menu = false }) {
                                fun navigate(target: Section) { menu = false; returnTo = page; page = target }
                                MenuOption(tr("收藏", "收藏", "Favorites"), Glyph.Heart) { navigate(Section.Favorites) }
                                MenuOption(tr("回顾", "回顧", "Memories"), Glyph.History) { navigate(Section.Review) }
                                MenuOption(tr("回收站", "回收筒", "Trash"), Glyph.Bin) { navigate(Section.Trash) }
                                HorizontalDivider(Modifier.padding(horizontal = 16.dp), thickness = JournalStyle.rule)
                                MenuOption(tr("个人", "個人", "Profile"), Glyph.Person) { menu = false; onProfile() }
                            }
                        }
                    }
                    if (page == Section.Calendar) Box(Modifier.widthIn(max = 740.dp)) { WeekdayRow() }
                } else if (page != Section.Search) {
                    Box(Modifier.widthIn(max = 740.dp)) { PreferencesHeader(title) { back() } }
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (main && !dayOpen) JournalNav(page == Section.Calendar) { tab ->
                when {
                    page == tab && tab == Section.Calendar -> {
                        selected = today
                        marked = today
                        pendingAnimate = true
                        pendingMonth = today
                    }
                    page == tab -> scope.launch {
                        if (state.firstVisibleItemIndex > 24) state.scrollToItem(18)
                        state.animateScrollToItem(0)
                    }
                    tab == Section.Calendar -> {
                        if (YearMonth.from(selected) != visibleMonth) selected = visibleMonth.atDay(1)
                        pendingMonth = visibleMonth.atDay(1)
                    }
                    else -> pendingMonth = selected
                }
                page = tab
            }
        }
    ) { padding ->
        BoxWithConstraints(Modifier.padding(padding).fillMaxSize().clipToBounds(), contentAlignment = Alignment.TopCenter) {
            // Reserve space for six rows. Switching months cannot change the baseline.
            val cellWidth = ((maxWidth.coerceAtMost(740.dp) - 32.dp) / 7).coerceIn(0.dp, 66.dp)
            val density = LocalDensity.current
            val label = with(density) { 17.sp.toDp() }
            val row = ((maxHeight - 76.dp) / 6).coerceAtLeast(64.dp)
            val head = (label + 3.dp).coerceAtLeast(21.dp) + 2.dp
            // 邮票小一圈留呼吸感，并随字号设置联动密度：
            // 调小字体邮票同步缩小，调大略放大但不占满格子。
            val fontFactor = density.fontScale.coerceIn(.82f, 1.1f)
            val cell = minOf(
                cellWidth * .84f * fontFactor,
                (row - head - 14.dp) * .8f
            ).coerceIn(24.dp, cellWidth * .92f)
            Column(Modifier.widthIn(max = 740.dp).fillMaxSize().background(homeBackdrop)) {
                if (page == Section.Search) {
                    SearchBarFields(search, { search = it }, tag, { tag = it }, index?.tags.orEmpty(),
                        from, { from = it }, to, { to = it }, today, ::back,
                        searchFocusRequested) { searchFocusRequested = true }
                }
                // Give each scroll owner its own lazy layout. Reusing one layout
                // across the pager, day and results can keep detached item layers
                // in the draw pass during rapid navigation on Android 8.
                if (dayOpen) {
                    DayList(selected, today, browsing, dayState, store, onView,
                        { detailId = it.id }, { add(selected) },
                        ::toggleFavorite, ::share, { move(setOf(it.id), true) })
                } else key(state) {
                    val listSurface = Modifier.fillMaxWidth().weight(1f).clipToBounds().background(homeBackdrop)
                    LazyColumn(listSurface, state,
                        contentPadding = PaddingValues(bottom = 112.dp)) {
                        if (page == Section.Home) item("month") { Spacer(Modifier.height(2.dp)) }
                        if (page == Section.Calendar) {
                            calendarMonths(state, months, today, days, store, cell, marked, ::openDay, ::add)
                            return@LazyColumn
                        }
                        if (page == Section.Review) item("review") {
                            ReviewFields(period, { period = it }, reviewDay, { reviewDay = it },
                                days.size, index?.count ?: 0)
                        }
                        if (page == Section.Trash && days.isNotEmpty()) item("batch") {
                            Row(Modifier.padding(horizontal = JournalStyle.pageInset)) {
                                TextButton(onClick = { move(days.values.flatten().map { it.id }.toSet(), false) }) {
                                    Text(tr("全部恢复", "全部還原", "Restore all"))
                                }
                                TextButton(onClick = { purge = days.values.flatten().map { it.id } }) {
                                    Text(tr("清空回收站", "清空回收筒", "Empty trash"), color = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                        if (emptySearch) {
                            item("hint") {
                                EmptyJournal(page, tr("关键词、日期或标签", "關鍵詞、日期或標籤",
                                    "Keyword, date or tag"), Modifier.padding(top = 52.dp))
                            }
                            return@LazyColumn
                        }
                        if (index != null && days.isEmpty()) item("empty") {
                            EmptyJournal(page, when (page) {
                                    Section.Home -> tr("轻点 ＋，写下第一篇日记", "輕點 ＋，寫下第一篇日記", "Tap + for your first entry")
                                    Section.Calendar -> tr("这一天还没有记录", "這一天還沒有記錄", "No entries for this day")
                                    Section.Favorites -> tr("收藏的日记会出现在这里", "收藏的日記會出現在這裡", "Your favorites will appear here")
                                    Section.Trash -> tr("回收站是空的", "回收筒是空的", "Trash is empty")
                                    else -> tr("没有找到日记", "沒有找到日記", "No matching entries")
                            }, Modifier.padding(top = 48.dp))
                        }
                        itemsIndexed(rows, key = { _, row -> row.key },
                            contentType = { _, row -> row is JournalRow.Heading }) { rowIndex, row ->
                            Column(Modifier.fillMaxWidth().clipToBounds()) {
                                when (row) {
                                    is JournalRow.Heading -> {
                                        if (page != Section.Home) DayHeading(row.day, today)
                                        else if (row.newMonth) {
                                            MonthHeading(YearMonth.from(row.day), today.year)
                                        } else Spacer(Modifier.height(10.dp))
                                    }
                                    is JournalRow.Record -> {
                                        val entry = row.entry
                                        if (page == Section.Home) {
                                            val nextRow = rows.getOrNull(rowIndex + 1)
                                            RailEntry(entry, store, row.day, today,
                                                if (row.first) days[row.day].orEmpty() else emptyList(), onView,
                                                { detailId = entry.id }, { openDay(row.day) },
                                                { toggleFavorite(entry) }, { share(entry) },
                                                { move(setOf(entry.id), true) },
                                                cardFirst = row.first,
                                                cardLast = nextRow !is JournalRow.Record || nextRow.day != row.day,
                                                showDivider = nextRow is JournalRow.Record && nextRow.day == row.day)
                                        } else EntryRow(entry, store, onView, { detailId = entry.id },
                                            { toggleFavorite(entry) },
                                            { move(setOf(entry.id), !entry.deleted) }, { purge = listOf(entry.id) },
                                            { share(entry) })
                                    }
                                }
                                val next = rows.getOrNull(rowIndex + 1)
                                if (page != Section.Home && row is JournalRow.Record && next is JournalRow.Record && next.day == row.day) {
                                    HorizontalDivider(Modifier.padding(start = 22.dp, end = 22.dp),
                                        thickness = JournalStyle.rule,
                                        color = paper.outlineVariant.copy(alpha = .5f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    }
    EntryActions(dayOpen, hasDraft, visible = main) { add(if (dayOpen) selected else today) }
    if (purge.isNotEmpty()) {
        PaperDialog(onDismissRequest = { purge = emptyList() },
            title = { Text(tr("永久删除 ${purge.size} 条日记？", "永久刪除 ${purge.size} 篇日記？", "Permanently delete ${purge.size} entries?")) },
            text = { Text(tr("独有照片一并删除，无法撤销。", "獨有相片一併刪除，無法復原。", "Unique photos go too. This can't be undone.")) },
            confirmButton = {
                TextButton(onClick = {
                    val ids = purge.toSet()
                    purge = emptyList()
                    runAction {
                        withContext(NonCancellable) { store.purge(ids) }
                        Toast.makeText(context, removed, Toast.LENGTH_SHORT).show()
                    }
                }) { Text(tr("永久删除", "永久刪除", "Delete forever"), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { purge = emptyList() }) { Text(tr("取消", "取消", "Cancel")) } }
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
    detail: (Entry) -> Unit, add: () -> Unit,
    favorite: (Entry) -> Unit, share: (Entry) -> Unit, delete: (Entry) -> Unit
) {
    val index = browsing.value
    val reducedMotion = rememberReducedMotion()
    if (index == null) {
        // Indeterminate indicators keep looping even with animations
        // removed; a quiet label carries the same information.
        if (reducedMotion) Text(tr("加载中…", "載入中…", "Loading…"),
            Modifier.padding(horizontal = JournalStyle.pageInset, vertical = 16.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        return
    }
    val records = index.days[date].orEmpty()
    key(date) {
        LazyColumn(Modifier.fillMaxSize().clipToBounds(), state, contentPadding = PaddingValues(bottom = 100.dp)) {
            item("date") { DayHeader(date, records, store) }
            if (records.isEmpty()) item("blank") {
                Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                    TextButton(onClick = add) {
                        Text(tr("写下这一天", "寫下這一天", "Write about this day"))
                    }
                }
            }
            items(records, key = { entry -> entry.id }) { entry ->
                Box(Modifier.fillMaxWidth().clipToBounds()) {
                    RailEntry(entry, store, date, today, null, onView, { detail(entry) }, {},
                        { favorite(entry) }, { share(entry) }, { delete(entry) })
                }
            }
        }
    }
}

@Composable
private fun DayHeading(day: LocalDate, today: LocalDate) {
    val locale = uiLocale()
    val pattern = tr("uuuu年M月d日  EEE", "uuuu年M月d日  EEE", "EEE, d MMM uuuu")
    val prefix = if (day == today) tr("今天  ·  ", "今天  ·  ", "Today  ·  ") else ""
    val heading = remember(day, pattern, locale) { day.format(DateTimeFormatter.ofPattern(pattern, locale)) }
    Text(prefix + heading,
        Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 6.dp),
        style = MaterialTheme.typography.titleSmall,
        color = if (day == today) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant)
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun EntryRow(
    entry: Entry, store: Store, onView: (List<String>, Int) -> Unit,
    edit: () -> Unit, favorite: () -> Unit, move: () -> Unit, purge: () -> Unit,
    share: () -> Unit
) {
    val color = MaterialTheme.colorScheme
    val editLabel = tr("查看日记", "檢視日記", "Read entry")
    val local = remember(entry.time, entry.zone) { Instant.ofEpochMilli(entry.time).atZone(ZoneId.of(entry.zone)) }
    var menu by remember { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val optionsLabel = tr("日记操作", "日記操作", "Entry options")
    Column(Modifier.fillMaxWidth().background(color.surface)
        .combinedClickable(onClickLabel = editLabel, onLongClickLabel = optionsLabel,
            onClick = { if (!entry.deleted) edit() },
            onLongClick = { haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true })
        .padding(start = 20.dp, end = 20.dp, bottom = 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val meta = remember(local, entry.mood, entry.weather) {
                val time = local.toLocalTime().withSecond(0).withNano(0).toString()
                listOf(time, entry.mood, entry.weather).filter { it.isNotBlank() }.joinToString("   ")
            }
            Text(meta,
                style = MaterialTheme.typography.labelLarge, color = color.onSurfaceVariant,
                modifier = Modifier.weight(1f), maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!entry.deleted) {
                RoundAction(favorite, lifted = false) { FavoriteInk(entry.favorite) }
            }
            Box {
                RoundAction({ menu = true }, lifted = false) {
                    MoreInk(tr("日记操作", "日記操作", "Entry options"),
                        tint = color.onSurfaceVariant)
                }
                PaperMenu(menu, onDismissRequest = { menu = false }) {
                    if (entry.deleted) {
                        MenuOption(tr("恢复", "還原", "Restore"), Glyph.Restore) { menu = false; move() }
                        MenuOption(tr("永久删除", "永久刪除", "Delete forever"), Glyph.Bin, danger = true) { menu = false; purge() }
                    } else {
                        MenuOption(editLabel, Glyph.Pen) { menu = false; edit() }
                        MenuOption(
                            if (entry.favorite) tr("取消收藏", "取消收藏", "Unfavorite")
                            else tr("收藏", "收藏", "Favorite"), Glyph.Heart
                        ) { menu = false; favorite() }
                        MenuOption(tr("分享", "分享", "Share"), Glyph.Share) { menu = false; share() }
                        MenuOption(tr("移入回收站", "移至回收筒", "Move to trash"), Glyph.Bin, danger = true) {
                            menu = false; move()
                        }
                    }
                }
            }
        }
        EntryBody(entry, store, onView)
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun RailEntry(
    entry: Entry, store: Store, date: LocalDate, today: LocalDate, day: List<Entry>?,
    onView: (List<String>, Int) -> Unit, read: () -> Unit, openDate: () -> Unit,
    favorite: () -> Unit, share: () -> Unit, delete: () -> Unit,
    cardFirst: Boolean = false, cardLast: Boolean = false,
    showDivider: Boolean = false
) {
    val colors = MaterialTheme.colorScheme
    val time = remember(entry.time, entry.zone) {
        Instant.ofEpochMilli(entry.time).atZone(ZoneId.of(entry.zone)).toLocalTime().withSecond(0).withNano(0).toString()
    }
    val readLabel = tr("查看日记", "檢視日記", "Read entry")
    val type = MaterialTheme.typography
    val dayView = day == null
    val card = !dayView
    val pressSource = remember { MutableInteractionSource() }
    var menu by remember(entry.id) { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    val optionsLabel = tr("日记操作", "日記操作", "Entry options")
    // 按天分组：左栏当天邮票+日期号只出现一次，右栏正文平铺，
    // 同日多条共用当天邮票、发丝线分隔；不再每条一张大卡片。
    val firstOfDay = !day.isNullOrEmpty()
    val topPad = when { dayView -> 10.dp; firstOfDay -> 16.dp; else -> 12.dp }
    Row(Modifier.fillMaxWidth()) {
        if (dayView) {
            Text(time, modifier = Modifier.width(JournalStyle.rail).padding(start = 8.dp, top = topPad + 3.dp),
                color = colors.onSurfaceVariant, style = type.labelSmall, maxLines = 1,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        } else if (firstOfDay) {
            val showDay = tr("查看当天", "檢視當天", "Show day")
            Column(Modifier.width(JournalStyle.rail).clickable(onClickLabel = showDay, onClick = openDate)
                .padding(top = topPad, bottom = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Postage(date, day.orEmpty(), store, Modifier.width(40.dp))
                Spacer(Modifier.height(5.dp))
                val dayText = date.dayOfMonth.toString().padStart(2, '0')
                if (date == today) {
                    Box(Modifier.size(26.dp).background(JournalStyle.today, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Text(dayText, maxLines = 1, style = type.labelMedium,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Bold,
                            color = JournalStyle.onToday)
                    }
                } else {
                    Text(dayText, maxLines = 1, style = type.labelMedium,
                        color = colors.onSurfaceVariant.copy(alpha = .75f))
                }
            }
        } else {
            Spacer(Modifier.width(JournalStyle.rail))
        }
        Box(Modifier.weight(1f).background(if (dayView) colors.surface else colors.surface)) {
        Column(Modifier.fillMaxWidth().combinedClickable(
                interactionSource = pressSource, indication = ripple(),
                onClickLabel = readLabel, onLongClickLabel = optionsLabel,
                onClick = read,
                onLongClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress); menu = true
                })
            .padding(start = 6.dp, top = topPad, end = 18.dp,
                bottom = when { dayView -> 14.dp; cardLast -> 18.dp; else -> 12.dp })) {
            EntryBody(entry, store, onView, footer = false)
            val showTime = card
            if (showTime || entry.favorite || entry.tags.isNotBlank() || entry.weather.isNotBlank() || entry.mood.isNotBlank()) {
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    val meta = listOf(if (showTime) time else "", entry.mood, entry.weather)
                        .filter(String::isNotBlank).joinToString("  ")
                    if (meta.isNotEmpty()) Text(meta, Modifier.weight(1f, fill = false).padding(end = 9.dp),
                        style = type.labelMedium, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (entry.favorite) {
                        Ink(Glyph.Heart, tr("收藏", "收藏", "Favorite"), Modifier.padding(end = 9.dp).size(14.dp),
                            colors.tertiary, true)
                    }
                    if (entry.tags.isNotBlank()) Tags(entry, Modifier.weight(1f))
                }
            }
        }
        PaperMenu(menu, onDismissRequest = { menu = false }) {
            MenuOption(
                if (entry.favorite) tr("取消收藏", "取消收藏", "Unfavorite")
                else tr("收藏", "收藏", "Favorite"), Glyph.Heart
            ) { menu = false; favorite() }
            MenuOption(tr("分享", "分享", "Share"), Glyph.Share) { menu = false; share() }
            MenuOption(tr("移入回收站", "移至回收筒", "Move to trash"), Glyph.Bin, danger = true) {
                menu = false; delete()
            }
        }
        if (showDivider) {
            HorizontalDivider(
                Modifier.align(Alignment.BottomCenter)
                    .padding(start = 6.dp, end = 18.dp),
                thickness = JournalStyle.rule,
                color = colors.outlineVariant.copy(alpha = .55f)
            )
        }
        }
    }
}

/** User-initiated share only: text plus original photos via FileProvider. */
private fun shareEntry(context: Context, store: Store, entry: Entry, title: String, failed: String) {
    try {
        val uris = entry.photos.mapNotNull { id ->
            // 原图在网盘时分享本地预览，不静默丢图；想分享原图
            // 先点开图片下载原图再分享。
            val file = store.file(id).takeIf { it.isFile }
                ?: store.thumb(id).takeIf { it.isFile }
            if (file != null) FileProvider.getUriForFile(context, "${context.packageName}.files", file)
            else null
        }
        val intent = if (uris.isEmpty()) {
            Intent(Intent.ACTION_SEND).setType("text/plain")
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).setType("image/*")
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
                .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*"))
        }
        if (entry.text.isNotBlank()) intent.putExtra(Intent.EXTRA_TEXT, entry.text)
        if (uris.isNotEmpty()) {
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newUri(context.contentResolver, title, uris.first()).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
        }
        context.startActivity(Intent.createChooser(intent, title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
    } catch (_: Exception) {
        Toast.makeText(context, failed, Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun Tags(entry: Entry, modifier: Modifier) {
    Text(remember(entry.tags) { entry.tagList().joinToString("   ") { "#$it" } }, modifier,
        color = MaterialTheme.colorScheme.secondary, style = MaterialTheme.typography.labelMedium,
        maxLines = 2, overflow = TextOverflow.Ellipsis)
}

@Composable
internal fun EntryBody(entry: Entry, store: Store, onView: (List<String>, Int) -> Unit, detail: Boolean = false, footer: Boolean = true) {
    Column(Modifier.fillMaxWidth()) {
        if (entry.text.isNotBlank()) {
            var limit by rememberSaveable(entry.id) { mutableIntStateOf(if (detail) 8000 else 320) }
            // Slicing up to 8000 chars on every recomposition (favorite
            // toggles, menu state) is pure allocation; keep the slice.
            val shown = remember(entry.text, limit) {
                val end = if (limit < entry.text.length && entry.text[limit - 1].isHighSurrogate())
                    limit - 1 else limit
                entry.text.take(end)
            }
            Text(shown, style = if (detail) MaterialTheme.typography.bodyLarge.copy(
                fontSize = 17.sp, lineHeight = 30.sp)
                else MaterialTheme.typography.bodyLarge.copy(lineHeight = 23.sp))
            if (limit < entry.text.length) {
                TextButton(onClick = { limit += 8000 }) {
                    Text(tr("展开更多", "展開更多", "Read more"))
                }
            }
        }
        if (entry.photos.isNotEmpty()) {
            if (entry.text.isNotBlank()) Spacer(Modifier.height(8.dp))
            val total = entry.photos.size
            if (total == 1) {
                val id = entry.photos.first()
                val height = if (detail) 278.dp else 140.dp
                // No reflow on decode. The image may adjust its width but the next line stays put.
                Box(Modifier.fillMaxWidth().height(height)) {
                    Photo(store, id, Modifier.clip(RoundedCornerShape(JournalStyle.photoCorner))
                        .border(JournalStyle.rule,
                            MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f),
                            RoundedCornerShape(JournalStyle.photoCorner))
                        .clickable { onView(entry.photos, 0) }, keepAspect = true)
                }
            } else {
                val columns = if (total == 2 || total == 4) 2 else 3
                val tiles = entry.photos.take(6)
                tiles.chunked(columns).forEachIndexed { row, images ->
                    if (row > 0) Spacer(Modifier.height(JournalStyle.photoGap))
                    Row(Modifier.then(if (detail) Modifier.widthIn(max = 680.dp) else Modifier)
                        .fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(JournalStyle.photoGap)) {
                        images.forEachIndexed { col, id ->
                            val index = row * columns + col
                            Box(Modifier.weight(1f).aspectRatio(if (detail) 1f else 1.2f)
                                .clip(RoundedCornerShape(JournalStyle.photoCorner))
                                .border(JournalStyle.rule,
                                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f),
                                    RoundedCornerShape(JournalStyle.photoCorner))
                                .clickable { onView(entry.photos, index) }) {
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
        }
        if (footer && entry.tags.isNotBlank()) Tags(entry, Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun journalFilterChipColors() = FilterChipDefaults.filterChipColors(
    containerColor = MaterialTheme.colorScheme.surface,
    labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
    selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
    selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer
)

@Composable
private fun SearchBarFields(
    search: String, setSearch: (String) -> Unit,
    tag: String, setTag: (String) -> Unit, tags: List<String>,
    from: LocalDate?, setFrom: (LocalDate?) -> Unit, to: LocalDate?, setTo: (LocalDate?) -> Unit,
    today: LocalDate, back: () -> Unit, focusRequested: Boolean, markFocusRequested: () -> Unit
) {
    val context = LocalContext.current
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val active = from != null || to != null || tag.isNotBlank()
    var expanded by rememberSaveable { mutableStateOf(active) }
    val label = tr("搜索", "搜尋", "Search")
    val cancel = tr("取消", "取消", "Cancel")
    val closeLabel = tr("返回", "返回", "Back")
    val filter = tr("按日期或标签筛选", "依日期或標籤篩選", "Filter by date or tag")
    Row(Modifier.fillMaxWidth().padding(start = 15.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).shadow(1.5.dp, CircleShape, spotColor = Color.Black.copy(alpha = .16f),
            ambientColor = Color.Black.copy(alpha = .09f)).clip(CircleShape).background(colors.surface)
            .border(JournalStyle.rule, colors.outlineVariant.copy(alpha = .7f), CircleShape)
            .padding(start = 14.dp, end = 1.dp).heightIn(min = 46.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Ink(Glyph.Search, modifier = Modifier.size(18.dp), color = colors.onSurfaceVariant)
            Spacer(Modifier.width(10.dp))
            BasicTextField(search, setSearch, Modifier.weight(1f).focusRequester(focus)
                .semantics { contentDescription = label },
                textStyle = type.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focusManager.clearFocus() }), singleLine = true,
                decorationBox = { field ->
                    Box(Modifier.heightIn(min = 44.dp), contentAlignment = Alignment.CenterStart) {
                        if (search.isEmpty()) Text(label, color = colors.onSurfaceVariant, style = type.bodyMedium)
                        field()
                    }
                })
            if (search.isNotEmpty()) IconButton(onClick = { setSearch("") }) {
                Ink(Glyph.Close, tr("清除", "清除", "Clear"), Modifier.size(17.dp), colors.onSurfaceVariant)
            }
            IconButton(onClick = { expanded = !expanded }) {
                Ink(Glyph.Adjust, filter, Modifier.size(20.dp), if (active || expanded) colors.primary else colors.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(8.dp))
        Box(Modifier.heightIn(min = 48.dp).clip(CircleShape)
            .clickable(role = Role.Button, onClick = back)
            .semantics { contentDescription = closeLabel }.padding(horizontal = 5.dp),
            contentAlignment = Alignment.Center) {
            Text(cancel, style = type.titleSmall, maxLines = 1)
        }
    }
    // Only the first entry into search grabs focus. Returning from a detail
    // page recomposes this bar and must not reopen the keyboard.
    LaunchedEffect(Unit) {
        if (!focusRequested) {
            focus.requestFocus()
            markFocusRequested()
        }
    }
    if (!expanded) return
    val filterColors = journalFilterChipColors()
    LazyRow(contentPadding = PaddingValues(horizontal = JournalStyle.pageInset), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (from != null || to != null || tag.isNotBlank()) item {
            TextButton(onClick = { setFrom(null); setTo(null); setTag("") }) {
                Text(tr("重置", "重設", "Reset"))
            }
        }
        item {
            FilterChip(selected = from != null, colors = filterColors, shape = CircleShape, border = null, onClick = {
                chooseDay(context, from ?: today, colors.background.luminance() < .5f) { date ->
                    setFrom(date)
                    if (to != null && date > to) setTo(null)
                }
            }, label = { Text(from?.toString() ?: tr("开始日期", "開始日期", "From")) })
        }
        item {
            FilterChip(selected = to != null, colors = filterColors, shape = CircleShape, border = null, onClick = {
                chooseDay(context, to ?: today, colors.background.luminance() < .5f) { date ->
                    setTo(date)
                    if (from != null && date < from) setFrom(null)
                }
            }, label = { Text(to?.toString() ?: tr("结束日期", "結束日期", "Until")) })
        }
        items(tags) { value ->
            FilterChip(selected = tag == value, colors = filterColors, shape = CircleShape, border = null, onClick = { setTag(if (tag == value) "" else value) },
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
            FilterChip(selected = period == option, onClick = { setPeriod(option) },
                shape = CircleShape, border = null,
                colors = journalFilterChipColors(),
                label = {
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
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val dayPattern = tr("M月d日", "M月d日", "d MMM")
    val locale = uiLocale()
    val dayLabel = remember(day, dayPattern, locale) {
        day.format(DateTimeFormatter.ofPattern(dayPattern, locale))
    }
    Row(Modifier.padding(horizontal = JournalStyle.pageInset), verticalAlignment = Alignment.CenterVertically) {
        if (period != ReviewPeriod.Photos && period != ReviewPeriod.Anniversary) {
            TextButton(onClick = { chooseDay(context, day, dark, setDay) }) {
                Text(when (period) {
                    ReviewPeriod.Month -> monthName(YearMonth.from(day))
                    ReviewPeriod.Year -> day.year.toString()
                    else -> dayLabel
                })
                Ink(Glyph.Arrow, modifier = Modifier.size(16.dp))
            }
            Spacer(Modifier.width(12.dp))
        }
        Text(tr("$days 天 · $count 条日记", "$days 天 · $count 篇日記", "$days days · $count entries"),
            Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2,
            overflow = TextOverflow.Ellipsis)
    }
}
