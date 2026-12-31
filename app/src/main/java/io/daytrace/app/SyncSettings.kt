package io.daytrace.app

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.daytrace.app.sync.AppearancePayload
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncConflict
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncPayload
import io.daytrace.app.sync.VersionedRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/**
 * 实验性同步设置界面（sync/v1 实验分支，默认关闭）。
 *
 * 只展示真实可用的本地目录同步；S3/WebDAV/自建服务端等未实现渠道
 * 不出现、不做假入口。加密未经独立安全审查，界面明示实验性质，
 * 不宣称生产级端到端加密。视觉延续设置页分组卡片与主色规范。
 */
@Composable
internal fun SyncSettings(store: Store, close: () -> Unit, fail: (Throwable) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val config = remember { SyncExperimentConfig(context) }
    var revision by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<SyncStatus?>(null) }
    var conflicts by remember { mutableStateOf<List<SyncConflict>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var recoveryShown by remember { mutableStateOf<String?>(null) }
    var joinOpen by rememberSaveable { mutableStateOf(false) }
    var joinSpaceId by rememberSaveable { mutableStateOf("") }
    var joinRecovery by rememberSaveable { mutableStateOf("") }
    var pendingTree by remember { mutableStateOf<Uri?>(null) }
    var pendingAction by rememberSaveable { mutableStateOf("") } // create | join
    var mergeConfirm by remember { mutableStateOf(false) }
    var stopConfirm by remember { mutableStateOf(false) }
    var forgetConfirm by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            try {
                status = store.syncStatus()
                conflicts = store.syncConflicts()
                revision++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(e)
            }
        }
    }
    LaunchedEffect(store) { refresh() }
    BackHandler { if (!busy) close() }

    fun run(action: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                message = withContext(Dispatchers.IO) { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = e.message ?: "操作失败"
            } finally {
                busy = false
                refresh()
            }
        }
    }

    val treePicker = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) {
            pendingTree = uri
            mergeConfirm = true
        }
    }

    fun finishSetup(confirmMerge: Boolean) {
        val uri = pendingTree ?: return
        val action = pendingAction
        pendingTree = null
        run {
            SafSyncAdapter.takePersistable(context, uri)
            val keys = SyncSpaceKeys(context)
            when (action) {
                "create" -> {
                    val (spaceId, recovery) = keys.createSpace()
                    try {
                        store.joinSync(spaceId, appearanceSync = false, confirmMerge)
                    } catch (e: Exception) {
                        keys.forgetSpace(spaceId)
                        throw e
                    }
                    config.spaceId = spaceId
                    config.treeUri = uri.toString()
                    config.enabled = true
                    config.pausedForKey = false
                    SyncScheduler.updatePeriodic(context)
                    withContext(Dispatchers.Main) { recoveryShown = recovery }
                    "同步空间已创建。请离线保存恢复密钥，它只完整显示这一次。"
                }
                "join" -> {
                    val spaceId = joinSpaceId.trim()
                    require(spaceId.isNotBlank()) { "请填写同步空间 ID" }
                    keys.joinWithRecoveryKey(spaceId, joinRecovery)
                    try {
                        store.joinSync(spaceId, appearanceSync = false, confirmMerge)
                    } catch (e: Exception) {
                        keys.forgetSpace(spaceId)
                        throw e
                    }
                    config.spaceId = spaceId
                    config.treeUri = uri.toString()
                    config.enabled = true
                    config.pausedForKey = false
                    SyncScheduler.updatePeriodic(context)
                    withContext(Dispatchers.Main) { joinRecovery = "" }
                    "已加入同步空间。"
                }
                else -> null
            }
        }
    }

    val colors = MaterialTheme.colorScheme
    @Suppress("UNUSED_EXPRESSION") revision // 配置变更后触发重组读取最新值
    Surface(Modifier.fillMaxSize(), color = colors.background) {
        Column(
            Modifier.windowInsetsPadding(
                WindowInsets.systemBars.union(WindowInsets.displayCutout)
            ).widthIn(max = 640.dp).fillMaxSize()
        ) {
            PreferencesHeader(tr("实验性同步", "實驗性同步", "Experimental sync")) {
                if (!busy) close()
            }
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(bottom = 40.dp)
            ) {
                Text(
                    tr(
                        "本地目录同步（实验）：数据加密后写入你选择的目录。加密尚未经过独立安全审查，请勿用真实重要日记测试；未开启时应用完全离线。",
                        "本機目錄同步（實驗）：資料加密後寫入你選擇的目錄。加密尚未經過獨立安全審查，請勿用真實重要日記測試；未開啟時應用完全離線。",
                        "Local-folder sync (experimental). Data is encrypted into a folder you choose. Encryption has not had an independent security review; do not test with important real diaries. Off means fully offline."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 21.dp, vertical = 10.dp)
                )
                val joined = config.spaceId != null
                SyncGroup(tr("状态", "狀態", "Status")) {
                    SyncRow(
                        tr("同步开关", "同步開關", "Sync"),
                        when {
                            !joined -> tr("尚未创建或加入同步空间", "尚未建立或加入同步空間", "No sync space yet")
                            config.pausedForKey -> tr("已暂停：密钥问题", "已暫停：金鑰問題", "Paused: key problem")
                            config.enabled -> tr("已开启", "已開啟", "On")
                            else -> tr("已暂停", "已暫停", "Paused")
                        },
                        checked = config.enabled,
                        enabled = joined && !busy
                    ) {
                        config.enabled = !config.enabled
                        if (config.enabled) {
                            SyncScheduler.updatePeriodic(context)
                            SyncScheduler.enqueueManual(context)
                        } else {
                            SyncScheduler.cancelAll(context)
                        }
                        revision++
                    }
                    if (joined) {
                        val last = config.lastSyncAt
                        SyncRow(
                            tr("上次成功同步", "上次成功同步", "Last successful sync"),
                            if (last == 0L) tr("尚无", "尚無", "Never")
                            else DateFormat.getDateTimeInstance().format(Date(last)),
                            enabled = false
                        ) {}
                        SyncRow(
                            tr("待同步项目", "待同步項目", "Pending items"),
                            (status?.pendingCount ?: 0).toString(),
                            enabled = false
                        ) {}
                        config.lastError?.let { error ->
                            SyncRow(
                                tr("最近失败", "最近失敗", "Last failure"),
                                error,
                                enabled = false
                            ) {}
                        }
                        if (!SafSyncAdapter.hasPersistable(context, config.treeUri)) {
                            SyncRow(
                                tr("目录授权已失效", "目錄授權已失效", "Folder access revoked"),
                                tr("请重新选择同步目录", "請重新選擇同步目錄", "Choose the folder again"),
                                enabled = false
                            ) {}
                        }
                        SyncRow(
                            tr("立即同步", "立即同步", "Sync now"),
                            if (busy) tr("同步中…", "同步中…", "Syncing…") else null,
                            enabled = config.enabled && !busy
                        ) {
                            run {
                                val report = SyncRunner.runOnce(context)
                                when {
                                    report == null -> "同步未开启"
                                    report.succeeded ->
                                        "同步完成：推送 ${report.pushed}，拉取 ${report.pulled}" +
                                            if (report.conflicts > 0) "，新冲突 ${report.conflicts}" else ""
                                    else -> "同步未完成：${report.errors.firstOrNull() ?: "请重试"}"
                                }
                            }
                        }
                    }
                }
                if (!joined) {
                    SyncGroup(tr("同步空间", "同步空間", "Sync space")) {
                        SyncRow(
                            tr("创建同步空间", "建立同步空間", "Create sync space"),
                            tr("选择目录并生成恢复密钥", "選擇目錄並產生恢復金鑰", "Choose a folder and generate a recovery key"),
                            enabled = !busy
                        ) {
                            pendingAction = "create"
                            treePicker.launch(null)
                        }
                        SyncRow(
                            tr("加入已有空间", "加入已有空間", "Join existing space"),
                            tr("填写空间 ID 与恢复密钥", "填寫空間 ID 與恢復金鑰", "Enter space ID and recovery key"),
                            enabled = !busy
                        ) { joinOpen = true }
                    }
                } else {
                    SyncGroup(tr("自动同步", "自動同步", "Automatic sync")) {
                        SyncRow(
                            tr("自动同步", "自動同步", "Automatic sync"),
                            tr("保存后合并调度，并定期检查", "儲存後合併排程，並定期檢查", "After saving, plus periodic checks"),
                            checked = config.autoSync,
                            enabled = !busy
                        ) {
                            config.autoSync = !config.autoSync
                            SyncScheduler.updatePeriodic(context)
                            revision++
                        }
                        SyncRow(
                            tr("仅 Wi-Fi 同步", "僅 Wi-Fi 同步", "Wi-Fi only"),
                            tr("本地目录不联网；此选项为后续联网渠道预留", "本機目錄不聯網；此選項為後續聯網渠道預留", "Local folders use no network; reserved for future online channels"),
                            checked = config.wifiOnly,
                            enabled = !busy
                        ) {
                            config.wifiOnly = !config.wifiOnly
                            SyncScheduler.updatePeriodic(context)
                            revision++
                        }
                        SyncRow(
                            tr("单写者降级确认", "單寫者降級確認", "Single-writer acknowledgement"),
                            tr(
                                "本地目录无法保证多设备同时写入安全。确认同一时间只有一台设备写入、其他设备等目录同步完成后再写。",
                                "本機目錄無法保證多裝置同時寫入安全。確認同一時間只有一台裝置寫入、其他裝置等目錄同步完成後再寫。",
                                "Local folders cannot guarantee safe simultaneous multi-device writes. Confirm only one device writes at a time."
                            ),
                            checked = config.singleWriterAcknowledged,
                            enabled = !busy
                        ) {
                            config.singleWriterAcknowledged = !config.singleWriterAcknowledged
                            revision++
                        }
                    }
                    SyncGroup(tr("密钥与空间", "金鑰與空間", "Key & space")) {
                        SyncRow(
                            tr("同步空间 ID", "同步空間 ID", "Sync space ID"),
                            config.spaceId,
                            enabled = false
                        ) {}
                        SyncRow(
                            tr("查看恢复密钥", "檢視恢復金鑰", "View recovery key"),
                            tr("等同密钥本身，请勿截图或发送给他人", "等同金鑰本身，請勿截圖或傳送給他人", "Equivalent to the key itself; never screenshot or share it"),
                            enabled = !busy
                        ) {
                            run {
                                val spaceId = config.spaceId ?: return@run null
                                val dataKey = SyncSpaceKeys(context).loadDataKey(spaceId)
                                try {
                                    val recovery = SyncCrypto.encodeRecoveryKey(dataKey)
                                    withContext(Dispatchers.Main) { recoveryShown = recovery }
                                } finally {
                                    SyncCrypto.wipe(dataKey)
                                }
                                null
                            }
                        }
                        SyncRow(
                            tr("停止同步", "停止同步", "Stop sync"),
                            tr("暂停并取消后台任务，保留本机数据与密钥", "暫停並取消背景工作，保留本機資料與金鑰", "Pause and cancel background work; local data and key stay"),
                            enabled = !busy
                        ) { stopConfirm = true }
                        SyncRow(
                            tr("退出同步空间", "退出同步空間", "Leave sync space"),
                            tr("删除本机密钥与目录授权，不删除日记", "刪除本機金鑰與目錄授權，不刪除日記", "Delete local key and folder access; diaries stay"),
                            enabled = !busy
                        ) { forgetConfirm = true }
                    }
                }
                if (conflicts.isNotEmpty()) {
                    SyncGroup(
                        tr("冲突记录", "衝突記錄", "Conflicts") + " (${conflicts.size})"
                    ) {
                        conflicts.forEach { conflict ->
                            ConflictBlock(conflict, busy) { payload ->
                                run {
                                    store.resolveSyncConflict(conflict.entityId, payload)
                                    "冲突已解决，解决结果将同步到其他设备。"
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
    }

    if (joinOpen) {
        PaperDialog(
            onDismissRequest = { joinOpen = false },
            title = { Text(tr("加入已有空间", "加入已有空間", "Join existing space")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = joinSpaceId,
                        onValueChange = { joinSpaceId = it },
                        label = { Text(tr("同步空间 ID", "同步空間 ID", "Sync space ID")) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = joinRecovery,
                        onValueChange = { joinRecovery = it },
                        label = { Text(tr("恢复密钥", "恢復金鑰", "Recovery key")) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(
                        tr(
                            "恢复密钥只在本机校验，不会上传或写入日志。",
                            "恢復金鑰只在本機驗證，不會上傳或寫入記錄。",
                            "The recovery key is only checked on this device."
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = joinSpaceId.isNotBlank() && joinRecovery.isNotBlank() && !busy,
                    onClick = {
                        joinOpen = false
                        pendingAction = "join"
                        treePicker.launch(null)
                    }
                ) { Text(tr("选择目录", "選擇目錄", "Choose folder")) }
            },
            dismissButton = {
                TextButton(onClick = { joinOpen = false }) {
                    Text(tr("取消", "取消", "Cancel"))
                }
            }
        )
    }
    if (mergeConfirm) {
        PaperDialog(
            onDismissRequest = { mergeConfirm = false; pendingTree = null },
            title = { Text(tr("合并本机已有日记？", "合併本機已有日記？", "Merge existing diaries?")) },
            text = {
                Text(
                    tr(
                        "如果本机已有日记，将把它们作为初始内容加入同步空间；空白设备直接加入。不会删除本机数据。",
                        "如果本機已有日記，將把它們作為初始內容加入同步空間；空白裝置直接加入。不會刪除本機資料。",
                        "Existing diaries on this device will be added to the sync space as initial content. Nothing local is deleted."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    mergeConfirm = false
                    finishSetup(confirmMerge = true)
                }) { Text(tr("合并并继续", "合併並繼續", "Merge and continue")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    mergeConfirm = false
                    finishSetup(confirmMerge = false)
                }) { Text(tr("仅空白加入", "僅空白加入", "Join only if empty")) }
            }
        )
    }
    recoveryShown?.let { recovery ->
        PaperDialog(
            onDismissRequest = { recoveryShown = null },
            title = { Text(tr("恢复密钥", "恢復金鑰", "Recovery key")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        tr(
                            "请抄写或离线保存。丢失恢复密钥且本机密钥失效时，同步空间数据将无法解密。",
                            "請抄寫或離線保存。遺失恢復金鑰且本機金鑰失效時，同步空間資料將無法解密。",
                            "Write it down or store it offline. Without it, a lost device key means the sync space cannot be decrypted."
                        )
                    )
                    Text(recovery, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                }
            },
            confirmButton = {
                TextButton(onClick = { recoveryShown = null }) {
                    Text(tr("我已保存", "我已保存", "I saved it"))
                }
            }
        )
    }
    if (stopConfirm) {
        PaperDialog(
            onDismissRequest = { stopConfirm = false },
            title = { Text(tr("停止同步？", "停止同步？", "Stop sync?")) },
            text = {
                Text(
                    tr(
                        "将暂停同步并取消后台任务。本机日记、同步空间与密钥保留，可随时重新开启。",
                        "將暫停同步並取消背景工作。本機日記、同步空間與金鑰保留，可隨時重新開啟。",
                        "Sync pauses and background work is cancelled. Diaries, space and key stay."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    stopConfirm = false
                    config.enabled = false
                    SyncScheduler.cancelAll(context)
                    revision++
                }) { Text(tr("停止", "停止", "Stop")) }
            },
            dismissButton = {
                TextButton(onClick = { stopConfirm = false }) {
                    Text(tr("取消", "取消", "Cancel"))
                }
            }
        )
    }
    if (forgetConfirm) {
        PaperDialog(
            onDismissRequest = { forgetConfirm = false },
            title = { Text(tr("退出同步空间？", "退出同步空間？", "Leave sync space?")) },
            text = {
                Text(
                    tr(
                        "将删除本机同步密钥与目录授权并停止同步。日记不删除；没有恢复密钥将无法重新加入该空间。",
                        "將刪除本機同步金鑰與目錄授權並停止同步。日記不刪除；沒有恢復金鑰將無法重新加入該空間。",
                        "The local sync key and folder access are deleted. Diaries stay; without the recovery key you cannot rejoin."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    forgetConfirm = false
                    run {
                        val spaceId = config.spaceId
                        SyncScheduler.cancelAll(context)
                        if (spaceId != null) SyncSpaceKeys(context).forgetSpace(spaceId)
                        SafSyncAdapter.releasePersistable(context, config.treeUri)
                        config.clearSpace()
                        "已退出同步空间，本机日记保留。"
                    }
                }) { Text(tr("退出", "退出", "Leave")) }
            },
            dismissButton = {
                TextButton(onClick = { forgetConfirm = false }) {
                    Text(tr("取消", "取消", "Cancel"))
                }
            }
        )
    }
    message?.let { text ->
        PaperDialog(
            onDismissRequest = { message = null },
            text = { Text(text) },
            confirmButton = {
                TextButton(onClick = { message = null }) {
                    Text(tr("确定", "確定", "OK"))
                }
            }
        )
    }
    if (busy) {
        PaperDialog(
            onDismissRequest = {},
            confirmButton = null,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(tr("处理中…", "處理中…", "Working…"))
                }
            }
        )
    }
}

@Composable
private fun SyncGroup(name: String, content: @Composable ColumnScope.() -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text(
        name,
        Modifier.padding(start = 21.dp, end = 21.dp, top = 19.dp, bottom = 8.dp)
            .semantics { heading() },
        color = colors.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall
    )
    Column(
        Modifier.fillMaxWidth().padding(horizontal = JournalStyle.pageInset)
            .clip(JournalStyle.group).background(colors.surface),
        content = content
    )
}

@Composable
private fun SyncRow(
    name: String,
    subtitle: String? = null,
    checked: Boolean? = null,
    enabled: Boolean = true,
    action: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 53.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(
                name,
                style = MaterialTheme.typography.bodyLarge,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
            }
        }
        if (checked != null) {
            Switch(checked = checked, onCheckedChange = { action() }, enabled = enabled)
        } else if (enabled) {
            TextButton(onClick = action) {
                Text(tr("打开", "開啟", "Open"))
            }
        }
    }
}

@Composable
private fun ConflictBlock(
    conflict: SyncConflict,
    busy: Boolean,
    resolve: (SyncPayload?) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            when (conflict.kind.name) {
                "ENTRY" -> tr("一篇日记在多台设备上被修改", "一篇日記在多台裝置上被修改", "An entry changed on multiple devices")
                "STAMP" -> tr("同一天的邮票标记不一致", "同一天的郵票標記不一致", "Stamp marks differ for one day")
                else -> tr("外观设置不一致", "外觀設定不一致", "Appearance settings differ")
            },
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold
        )
        conflict.versions.forEachIndexed { index, record ->
            Column(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(colors.surfaceVariant.copy(alpha = .45f))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    tr("版本 ${index + 1}", "版本 ${index + 1}", "Version ${index + 1}") +
                        " · " + DateFormat.getDateTimeInstance()
                            .format(Date(record.wallTimeEpochMilli)),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
                Text(
                    describePayload(record),
                    style = MaterialTheme.typography.bodyMedium
                )
                TextButton(
                    enabled = !busy,
                    onClick = { resolve(record.payload) }
                ) {
                    Text(
                        if (record.payload == null) {
                            tr("确认删除", "確認刪除", "Confirm deletion")
                        } else {
                            tr("保留这个版本", "保留這個版本", "Keep this version")
                        }
                    )
                }
            }
        }
    }
}

private fun describePayload(record: VersionedRecord): String =
    when (val payload = record.payload) {
        null -> "（已删除）"
        is EntryPayload -> buildString {
            append(payload.text.ifBlank { "（无正文）" }.take(240))
            if (payload.photoHashes.isNotEmpty()) {
                append("\n照片 ${payload.photoHashes.size} 张")
            }
            if (payload.tags.isNotEmpty()) append("\n标签：${payload.tags.joinToString("、")}")
            if (payload.trashed) append("\n（在回收站）")
            if (payload.favorite) append("\n（已收藏）")
        }
        is StampPayload -> "${payload.dateIso} · 邮票 ${payload.stampId}"
        is AppearancePayload -> "外观设置 ${payload.values.size} 项"
    }
