package io.daytrace.app

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.daytrace.app.sync.AppearancePayload
import io.daytrace.app.sync.DeviceRegistration
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.ServerDevice
import io.daytrace.app.sync.ServerSpace
import io.daytrace.app.sync.ServerSyncAdapter
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncChannelMigration
import io.daytrace.app.sync.SyncConflict
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndexCodec
import io.daytrace.app.sync.SyncKeyLifecycle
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
 * 四个已实现渠道：本地目录 / 自建服务器 / S3 / WebDAV。渠道配置、
 * 连接测试（能力探测）、创建/加入空间、凭据 Keystore 加密存储、
 * 设备登记/撤销、密钥轮换、渠道迁移均在此接线；未实现渠道不出现、
 * 不做假入口。加密未经独立安全审查，界面明示实验性质，不宣称
 * 生产级端到端加密；各联网渠道真实服务验证程度如实标注在表单中。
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
    var selectedChannel by rememberSaveable {
        mutableStateOf(SyncChannel.fromId(config.channelId).id)
    }
    val formState = remember {
        ChannelFormState(SyncChannelParams.fromConfig(config))
    }
    var ackChecked by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var joinOpen by rememberSaveable { mutableStateOf(false) }
    var joinSpaceId by rememberSaveable { mutableStateOf("") }
    // 恢复密钥只存内存，不进 rememberSaveable，避免落入界面状态保存。
    var joinRecovery by remember { mutableStateOf("") }
    var serverSpaces by remember { mutableStateOf<List<ServerSpace>>(emptyList()) }
    var pendingTree by remember { mutableStateOf<Uri?>(null) }
    var pendingAction by rememberSaveable { mutableStateOf("") }
    var pendingSetup by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    var mergeConfirm by remember { mutableStateOf(false) }
    var stopConfirm by remember { mutableStateOf(false) }
    var forgetConfirm by remember { mutableStateOf(false) }
    var editOpen by rememberSaveable { mutableStateOf(false) }
    var migrateOpen by rememberSaveable { mutableStateOf(false) }
    var migrateTarget by rememberSaveable { mutableStateOf(SyncChannel.S3.id) }
    var migrateConfirm by remember { mutableStateOf(false) }
    var devices by remember { mutableStateOf<List<DeviceRegistration>>(emptyList()) }
    var serverDevices by remember { mutableStateOf<List<ServerDevice>>(emptyList()) }
    var devicesLoaded by remember { mutableStateOf(false) }
    var revokeTarget by remember { mutableStateOf<DeviceRegistration?>(null) }
    var revokeServerTarget by remember { mutableStateOf<ServerDevice?>(null) }
    var rotateConfirm by remember { mutableStateOf(false) }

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

    val channel = SyncChannel.fromId(selectedChannel)
    val currentChannel = SyncChannel.fromId(config.channelId)
    val joined = config.spaceId != null

    fun saveChannelConfig(
        targetChannel: SyncChannel,
        spaceId: String,
        params: SyncChannelParams,
        credentials: Map<String, String>,
        treeUri: String?
    ) {
        config.channelId = targetChannel.id
        config.putChannelParams(params.toMap())
        config.spaceId = spaceId
        if (treeUri != null) config.treeUri = treeUri
        if (credentials.isNotEmpty()) {
            SyncCredentialStore(context).save(spaceId, targetChannel, credentials)
        }
        config.enabled = true
        config.pausedForKey = false
        config.lastError = null
        if (ackChecked) {
            SyncChannels.setSingleWriterAcknowledged(
                config, targetChannel, params, true
            )
        }
        SyncScheduler.updatePeriodic(context)
    }


    /**
     * 创建前核对目标位置为空：已有空间元数据说明该目录/前缀已被
     * 其他空间占用，拒绝在其上新建（应加入该空间或换位置）。
     */
    fun requireEmptyRemote(adapter: io.daytrace.app.sync.SyncAdapter) {
        if (adapter.get(SyncEngine.META_KEY) != null) {
            throw SyncException.Permanent(
                "该位置已有同步空间，不能在此新建；" +
                    "请改用加入已有空间，或换空目录/空前缀"
            )
        }
    }

    /**
     * 加入前核对远端空间：元数据必须存在、空间 ID 一致、且恢复密钥
     * 指纹与远端加密配置一致；不符拒绝落本机密钥，避免加入错空间。
     */
    fun verifyJoinRemote(
        adapter: io.daytrace.app.sync.SyncAdapter,
        spaceId: String,
        recoveryKeyText: String
    ) {
        val metaObject = adapter.get(SyncEngine.META_KEY)
            ?: throw SyncException.Permanent(
                "远端尚无同步空间数据：请先在创建设备上完成首次同步，" +
                    "或改用创建同步空间"
            )
        val meta = try {
            SyncIndexCodec.decodeMeta(
                String(metaObject.bytes, Charsets.UTF_8)
            )
        } catch (e: Exception) {
            throw SyncException.Integrity("远端空间元数据无法解析，拒绝加入", e)
        }
        if (meta.spaceId != spaceId) {
            throw SyncException.Permanent(
                "远端空间 ID 与填写的不一致，拒绝加入"
            )
        }
        val dataKey = try {
            SyncCrypto.decodeRecoveryKey(recoveryKeyText)
        } catch (e: SyncCrypto.SyncCryptoException) {
            throw SyncException.Permanent("恢复密钥不正确，请核对后重试", e)
        }
        try {
            val expected = "aes256gcm-v1:" +
                SyncCrypto.spaceFingerprint(dataKey, spaceId)
            if (meta.encryptionConfig != expected) {
                throw SyncException.Permanent(
                    "恢复密钥与该同步空间不匹配（或密钥已轮换，" +
                        "请用最新恢复密钥并确认轮换已完成）"
                )
            }
        } finally {
            SyncCrypto.wipe(dataKey)
        }
    }

    /**
     * 渠道迁移：暂停旧渠道调度 → 复制全部对象到新渠道并逐个校验 →
     * 切换配置。旧渠道数据保留不删；失败不切换、恢复旧渠道启用状态。
     * 目标为自建服务器不受支持（空间 ID 由服务端分配，见文档）。
     */
    suspend fun executeMigration(
        target: SyncChannel,
        targetTreeUri: String?
    ): String {
        val spaceId = config.spaceId
            ?: throw SyncException.Permanent("尚未加入同步空间")
        require(target != SyncChannel.SERVER) {
            "暂不支持迁入自建服务器（空间 ID 由服务端分配）"
        }
        require(target != currentChannel) { "目标渠道与当前渠道相同" }
        val wasEnabled = config.enabled
        config.enabled = false
        SyncScheduler.cancelAll(context)
        try {
            val sourceParams = SyncChannelParams.fromConfig(config)
            val sourceCredentials = SyncCredentialStore(context)
                .load(spaceId, currentChannel)
            val source = SyncChannels.buildAdapter(
                context, currentChannel, sourceParams, sourceCredentials,
                spaceId, config.treeUri
            )
            val targetParams = formState.toParams()
            val targetCredentials = formState.credentials(target, emptyMap())
            val targetAdapter = SyncChannels.buildAdapter(
                context, target, targetParams, targetCredentials,
                spaceId, targetTreeUri
            )
            val caps = SyncChannels.probe(target, targetAdapter)
            SyncChannels.requireWritable(caps, ackChecked, target)
            val report = SyncChannelMigration.migrate(
                source, targetAdapter, spaceId
            )
            // 校验通过才切换；旧渠道配置与数据保留，凭据不删除。
            saveChannelConfig(
                target, spaceId, targetParams, targetCredentials, targetTreeUri
            )
            config.enabled = wasEnabled
            if (wasEnabled) {
                SyncScheduler.updatePeriodic(context)
                SyncScheduler.enqueueManual(context)
            }
            withContext(Dispatchers.Main) {
                formState.clearSecrets()
                migrateOpen = false
                selectedChannel = target.id
            }
            return "迁移完成：共 ${report.totalObjects} 个对象，" +
                "复制 ${report.copiedObjects} 个" +
                "（${report.copiedBytes} 字节），" +
                "已存在同内容跳过 ${report.skippedIdentical} 个。" +
                "旧渠道数据保留未删，确认新渠道同步正常后可自行清理。"
        } catch (e: Exception) {
            config.enabled = wasEnabled
            if (wasEnabled) SyncScheduler.updatePeriodic(context)
            throw e
        }
    }
    /** 本地目录创建/加入（选目录后、合并确认后执行）。 */
    suspend fun migrateToLocal(uri: Uri): String {
        SafSyncAdapter.takePersistable(context, uri)
        return executeMigration(SyncChannel.LOCAL, uri.toString())
    }

    fun finishLocalSetup(confirmMerge: Boolean) {
        val uri = pendingTree ?: return
        val action = pendingAction
        pendingTree = null
        run {
            SafSyncAdapter.takePersistable(context, uri)
            val keys = SyncSpaceKeys(context)
            when (action) {
                "create" -> {
                    requireEmptyRemote(SafSyncAdapter(context, uri))
                    val (spaceId, recovery) = keys.createSpace()
                    try {
                        store.joinSync(spaceId, appearanceSync = false, confirmMerge)
                    } catch (e: Exception) {
                        keys.forgetSpace(spaceId)
                        throw e
                    }
                    saveChannelConfig(
                        SyncChannel.LOCAL, spaceId, formState.toParams(),
                        emptyMap(), uri.toString()
                    )
                    withContext(Dispatchers.Main) { recoveryShown = recovery }
                    "同步空间已创建。请离线保存恢复密钥，它只完整显示这一次。"
                }
                "join" -> {
                    val spaceId = joinSpaceId.trim()
                    require(spaceId.isNotBlank()) { "请填写同步空间 ID" }
                    verifyJoinRemote(
                        SafSyncAdapter(context, uri), spaceId, joinRecovery
                    )
                    keys.joinWithRecoveryKey(spaceId, joinRecovery)
                    try {
                        store.joinSync(spaceId, appearanceSync = false, confirmMerge)
                    } catch (e: Exception) {
                        keys.forgetSpace(spaceId)
                        throw e
                    }
                    saveChannelConfig(
                        SyncChannel.LOCAL, spaceId, formState.toParams(),
                        emptyMap(), uri.toString()
                    )
                    withContext(Dispatchers.Main) { joinRecovery = "" }
                    "已加入同步空间。"
                }
                "reselect" -> {
                    config.treeUri = uri.toString()
                    // 换目录后旧单写者确认失效，须在自动同步区重新确认。
                    config.singleWriterAckFor = null
                    config.singleWriterAcknowledged = false
                    "同步目录已更新。单写者降级确认已重置，请重新确认后再同步。"
                }
                "migrate" -> migrateToLocal(uri)
                else -> null
            }
        }
    }

    /** S3/WebDAV 创建/加入：先探测能力，能力不足须已确认单写者降级。 */
    fun setupObjectChannel(target: SyncChannel, create: Boolean, confirmMerge: Boolean) {
        run {
            val params = formState.toParams()
            val credentials = formState.credentials(target, emptyMap())
            val adapter = SyncChannels.buildAdapter(
                context, target, params, credentials, null, null
            )
            val caps = SyncChannels.probe(target, adapter)
            withContext(Dispatchers.Main) {
                testMessage = "连接测试：" + SyncChannels.describe(caps)
            }
            SyncChannels.requireWritable(caps, ackChecked, target)
            val keys = SyncSpaceKeys(context)
            val spaceId: String
            var recovery: String? = null
            if (create) {
                requireEmptyRemote(adapter)
                val created = keys.createSpace()
                spaceId = created.first
                recovery = created.second
            } else {
                spaceId = joinSpaceId.trim()
                require(spaceId.isNotBlank()) { "请填写同步空间 ID" }
                verifyJoinRemote(adapter, spaceId, joinRecovery)
                keys.joinWithRecoveryKey(spaceId, joinRecovery)
            }
            try {
                store.joinSync(spaceId, appearanceSync = false, confirmMerge)
            } catch (e: Exception) {
                keys.forgetSpace(spaceId)
                throw e
            }
            saveChannelConfig(target, spaceId, params, credentials, null)
            withContext(Dispatchers.Main) {
                formState.clearSecrets()
                joinRecovery = ""
                if (recovery != null) recoveryShown = recovery
            }
            if (create) {
                "同步空间已创建。请离线保存恢复密钥，它只完整显示这一次。"
            } else {
                "已加入同步空间。首次同步将校验远端空间与密钥是否匹配。"
            }
        }
    }

    /** 自建服务器创建/加入：登录登记设备，只保存令牌不保存密码。 */
    fun setupServer(create: Boolean, confirmMerge: Boolean) {
        run {
            val params = formState.toParams()
            require(formState.serverPassword.isNotEmpty()) { "请填写登录密码" }
            val meta = ServerSyncAdapter.fetchMeta(
                params.serverBaseUrl,
                connectTimeoutMs = params.connectTimeoutMs,
                readTimeoutMs = params.readTimeoutMs,
                allowInsecureHttp = params.serverAllowInsecureHttp
            )
            if (meta.apiVersion < ServerSyncAdapter.SUPPORTED_API_VERSION ||
                meta.minClientApiVersion > ServerSyncAdapter.SUPPORTED_API_VERSION
            ) {
                throw SyncException.Permanent(
                    "服务端 API 版本不兼容（server=${meta.apiVersion}），" +
                        "请升级服务端或应用"
                )
            }
            val login = ServerSyncAdapter.login(
                baseUrl = params.serverBaseUrl,
                username = params.serverUsername,
                password = formState.serverPassword,
                deviceName = params.serverDeviceName.ifBlank { "Android" },
                allowInsecureHttp = params.serverAllowInsecureHttp,
                connectTimeoutMs = params.connectTimeoutMs,
                readTimeoutMs = params.readTimeoutMs
            )
            val credentials = mapOf(
                SyncCredentialKeys.SERVER_TOKEN to login.token,
                SyncCredentialKeys.SERVER_DEVICE_ID to login.deviceId
            )
            val keys = SyncSpaceKeys(context)
            val spaceId: String
            var recovery: String? = null
            if (create) {
                val space = ServerSyncAdapter.createSpace(
                    baseUrl = params.serverBaseUrl,
                    token = login.token,
                    name = formState.serverSpaceName.ifBlank { "拾光日记" },
                    allowInsecureHttp = params.serverAllowInsecureHttp,
                    connectTimeoutMs = params.connectTimeoutMs,
                    readTimeoutMs = params.readTimeoutMs
                )
                spaceId = space.spaceId
                recovery = keys.createSpaceFor(spaceId)
            } else {
                spaceId = joinSpaceId.trim()
                require(spaceId.isNotBlank()) {
                    "请选择或填写服务端同步空间 ID"
                }
                // 先校验令牌有权访问该空间，再落本机密钥。
                val adapter = SyncChannels.buildAdapter(
                    context, SyncChannel.SERVER, params, credentials,
                    spaceId, null
                )
                SyncChannels.probe(SyncChannel.SERVER, adapter)
                verifyJoinRemote(adapter, spaceId, joinRecovery)
                keys.joinWithRecoveryKey(spaceId, joinRecovery)
            }
            try {
                store.joinSync(spaceId, appearanceSync = false, confirmMerge)
            } catch (e: Exception) {
                keys.forgetSpace(spaceId)
                throw e
            }
            saveChannelConfig(
                SyncChannel.SERVER, spaceId, params, credentials, null
            )
            withContext(Dispatchers.Main) {
                formState.clearSecrets()
                joinRecovery = ""
                if (recovery != null) recoveryShown = recovery
            }
            if (create) {
                "服务端同步空间已创建。请离线保存恢复密钥，它只完整显示这一次。"
            } else {
                "已加入服务端同步空间。"
            }
        }
    }

    fun askMerge(setup: (Boolean) -> Unit) {
        pendingSetup = setup
        mergeConfirm = true
    }

    /** 连接测试：只探测不保存（服务端只查 /v1/meta，不登录）。 */
    fun testConnection(target: SyncChannel) {
        run {
            val params = formState.toParams()
            val result = when (target) {
                SyncChannel.LOCAL -> "本地目录无需连接测试，创建/加入时选择目录。"
                SyncChannel.SERVER -> {
                    val meta = ServerSyncAdapter.fetchMeta(
                        params.serverBaseUrl,
                        connectTimeoutMs = params.connectTimeoutMs,
                        readTimeoutMs = params.readTimeoutMs,
                        allowInsecureHttp = params.serverAllowInsecureHttp
                    )
                    "服务端可达：版本 ${meta.serverVersion}，API ${meta.apiVersion}，" +
                        "条件写=${meta.conditionalWrite} 强一致列举=${meta.consistentList}" +
                        " 原子写=${meta.atomicWrite}。登录后还会校验令牌与空间。"
                }
                SyncChannel.S3, SyncChannel.WEBDAV -> {
                    val spaceId = config.spaceId
                    val existing = if (joined && spaceId != null) {
                        SyncCredentialStore(context).load(spaceId, target)
                    } else {
                        emptyMap()
                    }
                    val adapter = SyncChannels.buildAdapter(
                        context, target, params,
                        formState.credentials(target, existing), spaceId, null
                    )
                    val caps = SyncChannels.probe(target, adapter)
                    "连接测试：" + SyncChannels.describe(caps) +
                        if (caps.supportsMultiDeviceWrite()) ""
                        else "。能力不足：${SyncChannels.describeMissing(caps)}，" +
                            "需确认单写者降级才能推送。"
                }
            }
            withContext(Dispatchers.Main) { testMessage = result }
            null
        }
    }

    /** 已加入时保存渠道配置修改（凭据留空保留已保存值），保存前探测。 */
    fun saveEditedChannel() {
        run {
            val spaceId = config.spaceId ?: return@run null
            val params = formState.toParams()
            val existing = SyncCredentialStore(context)
                .load(spaceId, currentChannel)
            var credentials = formState.credentials(currentChannel, existing)
            if (currentChannel == SyncChannel.SERVER &&
                formState.serverPassword.isNotEmpty()
            ) {
                val login = ServerSyncAdapter.login(
                    baseUrl = params.serverBaseUrl,
                    username = params.serverUsername,
                    password = formState.serverPassword,
                    deviceName = params.serverDeviceName.ifBlank { "Android" },
                    allowInsecureHttp = params.serverAllowInsecureHttp,
                    connectTimeoutMs = params.connectTimeoutMs,
                    readTimeoutMs = params.readTimeoutMs
                )
                credentials = mapOf(
                    SyncCredentialKeys.SERVER_TOKEN to login.token,
                    SyncCredentialKeys.SERVER_DEVICE_ID to login.deviceId
                )
            }
            val adapter = SyncChannels.buildAdapter(
                context, currentChannel, params, credentials,
                spaceId, config.treeUri
            )
            val caps = SyncChannels.probe(currentChannel, adapter)
            val existingMeta = adapter.get(SyncEngine.META_KEY)
            if (existingMeta != null) {
                val meta = SyncIndexCodec.decodeMeta(
                    String(existingMeta.bytes, Charsets.UTF_8)
                )
                if (meta.spaceId != spaceId) {
                    throw SyncException.Permanent(
                        "新位置已有其他同步空间，拒绝保存；" +
                            "换渠道请用渠道迁移"
                    )
                }
            }
            config.putChannelParams(params.toMap())
            if (credentials.isNotEmpty()) {
                SyncCredentialStore(context)
                    .save(spaceId, currentChannel, credentials)
            }
            withContext(Dispatchers.Main) {
                formState.clearSecrets()
                testMessage = "已保存。连接测试：" + SyncChannels.describe(caps)
            }
            "渠道配置已保存。位置变更后单写者确认可能已失效，同步前会再次探测。"
        }
    }


    /** 当前渠道适配器 + 密钥（设备管理/轮换共用，调用方清零密钥）。 */
    fun currentAdapterAndKeys(): Triple<io.daytrace.app.sync.SyncAdapter, ByteArray, ByteArray?> {
        val spaceId = config.spaceId
            ?: throw SyncException.Permanent("尚未加入同步空间")
        val params = SyncChannelParams.fromConfig(config)
        val credentials = SyncCredentialStore(context)
            .load(spaceId, currentChannel)
        val adapter = SyncChannels.buildAdapter(
            context, currentChannel, params, credentials,
            spaceId, config.treeUri
        )
        val caps = SyncChannels.probe(currentChannel, adapter)
        SyncChannels.requireWritable(
            caps,
            SyncChannels.isSingleWriterAcknowledged(
                config, currentChannel, params
            ),
            currentChannel
        )
        val keys = SyncSpaceKeys(context)
        return Triple(
            adapter, keys.loadDataKey(spaceId),
            keys.loadPreviousDataKey(spaceId)
        )
    }

    fun loadDevices() {
        run {
            val spaceId = config.spaceId ?: return@run null
            val (adapter, dataKey, previousKey) = currentAdapterAndKeys()
            try {
                val deviceId = status?.deviceId
                if (deviceId != null) {
                    SyncDeviceOperations.ensureRegistered(
                        adapter, spaceId, deviceId, SyncSpaceKeys(context),
                        dataKey, SyncSpaceKeys(context).keyEpoch(spaceId),
                        previousKey
                    )
                }
                val registrations = SyncDeviceOperations.listRegistrations(
                    adapter, spaceId, dataKey, previousKey
                )
                val serverList = if (currentChannel == SyncChannel.SERVER) {
                    (adapter as ServerSyncAdapter).listDevices()
                } else {
                    emptyList()
                }
                withContext(Dispatchers.Main) {
                    devices = registrations
                    serverDevices = serverList
                    devicesLoaded = true
                }
                null
            } finally {
                SyncCrypto.wipe(dataKey)
                previousKey?.let { SyncCrypto.wipe(it) }
            }
        }
    }

    val treePicker = rememberLauncherForActivityResult(OpenDocumentTree()) { uri ->
        if (uri != null) {
            pendingTree = uri
            when (pendingAction) {
                "create", "join" -> askMerge { confirm ->
                    finishLocalSetup(confirm)
                }
                "reselect" -> finishLocalSetup(confirmMerge = false)
                "migrate" -> migrateConfirm = true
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
                        "实验同步：本地目录 / 自建服务器 / S3 / WebDAV 四渠道，数据加密后写入所选渠道。加密尚未经过独立安全审查，请勿用真实重要日记测试；未开启时应用完全离线。",
                        "實驗同步：本機目錄 / 自建伺服器 / S3 / WebDAV 四渠道，資料加密後寫入所選渠道。加密尚未經過獨立安全審查，請勿用真實重要日記測試；未開啟時應用完全離線。",
                        "Experimental sync over local folder / self-hosted server / S3 / WebDAV. Encryption has not had an independent security review; do not test with important real diaries. Off means fully offline."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 21.dp, vertical = 10.dp)
                )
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
                        SyncRow(
                            tr("当前渠道", "目前渠道", "Channel"),
                            channelName(currentChannel),
                            enabled = false
                        ) {}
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
                        if (currentChannel == SyncChannel.LOCAL &&
                            !SafSyncAdapter.hasPersistable(context, config.treeUri)
                        ) {
                            SyncRow(
                                tr("目录授权已失效", "目錄授權已失效", "Folder access revoked"),
                                tr("请在渠道设置中重新选择同步目录", "請在渠道設定中重新選擇同步目錄", "Choose the folder again in channel settings"),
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
                    SyncGroup(tr("选择渠道", "選擇渠道", "Choose channel")) {
                        SyncChannel.entries.forEach { option ->
                            ChannelChoiceRow(
                                name = channelName(option),
                                subtitle = channelSubtitle(option),
                                selected = channel == option,
                                enabled = !busy
                            ) {
                                selectedChannel = option.id
                                testMessage = null
                            }
                        }
                    }
                    SyncGroup(
                        tr("渠道配置", "渠道配置", "Channel settings") +
                            " · " + channelName(channel)
                    ) {
                        ChannelForm(channel, formState, enabled = !busy)
                        if (channel != SyncChannel.SERVER) {
                            AckRow(ackChecked, !busy) { ackChecked = it }
                        }
                        if (channel != SyncChannel.LOCAL) {
                            SyncRow(
                                tr("连接测试", "連線測試", "Test connection"),
                                tr(
                                    "实测渠道能力，不保存配置",
                                    "實測渠道能力，不保存配置",
                                    "Probe capabilities without saving"
                                ),
                                enabled = !busy
                            ) { testConnection(channel) }
                        }
                        testMessage?.let { text ->
                            Text(
                                text,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(
                                    horizontal = 14.dp, vertical = 8.dp
                                )
                            )
                        }
                    }
                    SyncGroup(tr("同步空间", "同步空間", "Sync space")) {
                        when (channel) {
                            SyncChannel.LOCAL -> {
                                SyncRow(
                                    tr("创建同步空间", "建立同步空間", "Create sync space"),
                                    if (ackChecked) {
                                        tr("选择目录并生成恢复密钥", "選擇目錄並產生恢復金鑰", "Choose a folder and generate a recovery key")
                                    } else {
                                        tr("请先确认上方单写者降级", "請先確認上方單寫者降級", "Confirm single-writer mode above first")
                                    },
                                    enabled = !busy && ackChecked
                                ) {
                                    pendingAction = "create"
                                    treePicker.launch(null)
                                }
                                SyncRow(
                                    tr("加入已有空间", "加入已有空間", "Join existing space"),
                                    tr("填写空间 ID 与恢复密钥", "填寫空間 ID 與恢復金鑰", "Enter space ID and recovery key"),
                                    enabled = !busy && ackChecked
                                ) { joinOpen = true }
                            }
                            SyncChannel.S3, SyncChannel.WEBDAV -> {
                                SyncRow(
                                    tr("创建同步空间", "建立同步空間", "Create sync space"),
                                    tr(
                                        "先探测能力，再生成空间与恢复密钥",
                                        "先探測能力，再產生空間與恢復金鑰",
                                        "Probe first, then create space and recovery key"
                                    ),
                                    enabled = !busy
                                ) {
                                    askMerge { confirm ->
                                        setupObjectChannel(channel, true, confirm)
                                    }
                                }
                                JoinFields(
                                    joinSpaceId, { joinSpaceId = it },
                                    joinRecovery, { joinRecovery = it },
                                    !busy
                                )
                                SyncRow(
                                    tr("加入已有空间", "加入已有空間", "Join existing space"),
                                    tr(
                                        "空间 ID 与恢复密钥须与创建设备一致",
                                        "空間 ID 與恢復金鑰須與建立裝置一致",
                                        "Space ID and recovery key from the creating device"
                                    ),
                                    enabled = !busy &&
                                        joinSpaceId.isNotBlank() &&
                                        joinRecovery.isNotBlank()
                                ) {
                                    askMerge { confirm ->
                                        setupObjectChannel(channel, false, confirm)
                                    }
                                }
                            }
                            SyncChannel.SERVER -> {
                                Column(
                                    Modifier.padding(
                                        horizontal = 14.dp, vertical = 10.dp
                                    ),
                                    verticalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    OutlinedTextField(
                                        value = formState.serverSpaceName,
                                        onValueChange = {
                                            formState.serverSpaceName = it
                                        },
                                        label = {
                                            Text(
                                                tr(
                                                    "新空间名称（创建时）",
                                                    "新空間名稱（建立時）",
                                                    "New space name (when creating)"
                                                )
                                            )
                                        },
                                        singleLine = true,
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                                SyncRow(
                                    tr("登录并创建空间", "登入並建立空間", "Log in and create space"),
                                    tr(
                                        "生成恢复密钥，服务端只存密文对象",
                                        "產生恢復金鑰，伺服器只存密文物件",
                                        "Generates a recovery key; server stores ciphertext only"
                                    ),
                                    enabled = !busy
                                ) {
                                    askMerge { confirm ->
                                        setupServer(true, confirm)
                                    }
                                }
                                SyncRow(
                                    tr("登录并列出我的空间", "登入並列出我的空間", "Log in and list my spaces"),
                                    tr(
                                        "加入已有空间前先选空间",
                                        "加入已有空間前先選空間",
                                        "Pick a space before joining"
                                    ),
                                    enabled = !busy
                                ) {
                                    run {
                                        val params = formState.toParams()
                                        require(
                                            formState.serverPassword.isNotEmpty()
                                        ) { "请填写登录密码" }
                                        val login = ServerSyncAdapter.login(
                                            baseUrl = params.serverBaseUrl,
                                            username = params.serverUsername,
                                            password = formState.serverPassword,
                                            deviceName = params.serverDeviceName
                                                .ifBlank { "Android" },
                                            allowInsecureHttp =
                                                params.serverAllowInsecureHttp,
                                            connectTimeoutMs =
                                                params.connectTimeoutMs,
                                            readTimeoutMs = params.readTimeoutMs
                                        )
                                        val spaces = ServerSyncAdapter.listSpaces(
                                            baseUrl = params.serverBaseUrl,
                                            token = login.token,
                                            allowInsecureHttp =
                                                params.serverAllowInsecureHttp,
                                            connectTimeoutMs =
                                                params.connectTimeoutMs,
                                            readTimeoutMs = params.readTimeoutMs
                                        )
                                        withContext(Dispatchers.Main) {
                                            serverSpaces = spaces
                                            if (spaces.size == 1) {
                                                joinSpaceId = spaces[0].spaceId
                                            }
                                        }
                                        "已登录：${login.username}，共 ${spaces.size} 个空间。" +
                                            "注意：本次登录已在服务端登记一台设备，" +
                                            "加入时还会再登记一次，未用设备可在服务端撤销。"
                                    }
                                }
                                serverSpaces.forEach { space ->
                                    ChannelChoiceRow(
                                        name = space.name.ifBlank { space.spaceId },
                                        subtitle = space.spaceId +
                                            " · ${space.objectCount} 个对象",
                                        selected = joinSpaceId == space.spaceId,
                                        enabled = !busy
                                    ) { joinSpaceId = space.spaceId }
                                }
                                JoinFields(
                                    joinSpaceId, { joinSpaceId = it },
                                    joinRecovery, { joinRecovery = it },
                                    !busy
                                )
                                SyncRow(
                                    tr("加入所选空间", "加入所選空間", "Join selected space"),
                                    tr(
                                        "还需该空间的恢复密钥才能解密",
                                        "還需該空間的恢復金鑰才能解密",
                                        "The space recovery key is also required"
                                    ),
                                    enabled = !busy &&
                                        joinSpaceId.isNotBlank() &&
                                        joinRecovery.isNotBlank()
                                ) {
                                    askMerge { confirm ->
                                        setupServer(false, confirm)
                                    }
                                }
                            }
                        }
                    }
                }
                if (joined) {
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
                            if (currentChannel == SyncChannel.LOCAL) {
                                tr("本地目录不联网；开启后也会等非计量网络", "本機目錄不聯網；開啟後也會等非計量網路", "Local folders use no network; still waits for unmetered network")
                            } else {
                                tr("仅在非计量网络下自动同步", "僅在非計量網路下自動同步", "Automatic sync on unmetered networks only")
                            },
                            checked = config.wifiOnly,
                            enabled = !busy
                        ) {
                            config.wifiOnly = !config.wifiOnly
                            SyncScheduler.updatePeriodic(context)
                            revision++
                        }
                        val params = SyncChannelParams.fromConfig(config)
                        SyncRow(
                            tr("单写者降级确认", "單寫者降級確認", "Single-writer acknowledgement"),
                            when (currentChannel) {
                                SyncChannel.SERVER -> tr(
                                    "自建服务器支持多设备写入，无需降级；此开关不影响服务端渠道。",
                                    "自建伺服器支援多裝置寫入，無需降級；此開關不影響伺服器渠道。",
                                    "The server supports multi-device writes; this does not affect it."
                                )
                                SyncChannel.LOCAL -> tr(
                                    "本地目录无法保证多设备同时写入安全。确认同一时间只有一台设备写入、其他设备等目录同步完成后再写。",
                                    "本機目錄無法保證多裝置同時寫入安全。確認同一時間只有一台裝置寫入、其他裝置等目錄同步完成後再寫。",
                                    "Local folders cannot guarantee safe simultaneous writes. Confirm only one device writes at a time."
                                )
                                else -> tr(
                                    "每次同步前都会实测渠道能力；能力不足时，只有确认单写者降级（同一时间只有一台设备写入）才允许推送。换端点/桶/前缀后确认自动失效。",
                                    "每次同步前都會實測渠道能力；能力不足時，只有確認單寫者降級（同一時間只有一台裝置寫入）才允許推送。換端點/桶/前綴後確認自動失效。",
                                    "Capabilities are probed before every session; if insufficient, pushing requires this acknowledgement. Changing location resets it."
                                )
                            },
                            checked = SyncChannels.isSingleWriterAcknowledged(
                                config, currentChannel, params
                            ),
                            enabled = !busy
                        ) {
                            val now = SyncChannels.isSingleWriterAcknowledged(
                                config, currentChannel, params
                            )
                            SyncChannels.setSingleWriterAcknowledged(
                                config, currentChannel, params, !now
                            )
                            revision++
                        }
                    }
                    SyncGroup(tr("渠道设置", "渠道設定", "Channel settings")) {
                        SyncRow(
                            tr("编辑当前渠道配置", "編輯目前渠道配置", "Edit channel settings"),
                            channelName(currentChannel) + tr(
                                "；凭据留空保留已保存值",
                                "；憑證留空保留已保存值",
                                "; blank secrets keep saved values"
                            ),
                            enabled = !busy
                        ) { editOpen = !editOpen }
                        if (editOpen) {
                            if (currentChannel == SyncChannel.LOCAL) {
                                SyncRow(
                                    tr("重新选择同步目录", "重新選擇同步目錄", "Choose folder again"),
                                    config.treeUri,
                                    enabled = !busy
                                ) {
                                    pendingAction = "reselect"
                                    treePicker.launch(null)
                                }
                            } else {
                                ChannelForm(
                                    currentChannel, formState,
                                    enabled = !busy,
                                    secretHint = tr(
                                        "留空保留已保存凭据",
                                        "留空保留已保存憑證",
                                        "Blank keeps saved credential"
                                    )
                                )
                                if (currentChannel == SyncChannel.SERVER) {
                                    Text(
                                        tr(
                                            "填写密码保存将重新登录并刷新设备令牌；留空只改地址等参数并校验现有令牌。",
                                            "填寫密碼儲存將重新登入並刷新裝置令牌；留空只改地址等參數並驗證現有令牌。",
                                            "Saving with a password re-logs in and refreshes the token; blank keeps it."
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            horizontal = 14.dp, vertical = 4.dp
                                        )
                                    )
                                }
                                SyncRow(
                                    tr("连接测试", "連線測試", "Test connection"),
                                    null,
                                    enabled = !busy
                                ) { testConnection(currentChannel) }
                                SyncRow(
                                    tr("保存渠道配置", "儲存渠道配置", "Save channel settings"),
                                    tr(
                                        "保存前先探测，探测失败不保存",
                                        "儲存前先探測，探測失敗不儲存",
                                        "Probes first; nothing saved on failure"
                                    ),
                                    enabled = !busy
                                ) { saveEditedChannel() }
                                testMessage?.let { text ->
                                    Text(
                                        text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            horizontal = 14.dp, vertical = 8.dp
                                        )
                                    )
                                }
                            }
                        }
                    }
                    SyncGroup(tr("设备与密钥", "裝置與金鑰", "Devices & keys")) {
                        SyncRow(
                            tr("加载设备列表", "載入裝置列表", "Load devices"),
                            tr(
                                "登记本机并列出已登记设备（需联网渠道可达）",
                                "登記本機並列出已登記裝置（需聯網渠道可達）",
                                "Register this device and list registered devices"
                            ),
                            enabled = !busy
                        ) { loadDevices() }
                        if (devicesLoaded && devices.isEmpty()) {
                            SyncRow(
                                tr("暂无设备登记记录", "暫無裝置登記記錄", "No device registrations"),
                                null,
                                enabled = false
                            ) {}
                        }
                        devices.forEach { device ->
                            val isSelf = device.deviceId == status?.deviceId
                            SyncRow(
                                (if (isSelf) {
                                    tr("本机", "本機", "This device")
                                } else {
                                    tr("设备", "裝置", "Device")
                                }) + " " + device.deviceId.take(8) + "…",
                                (if (device.revoked) {
                                    tr("已撤销", "已撤銷", "Revoked")
                                } else {
                                    tr("活跃", "活躍", "Active")
                                }) + " · " + tr("密钥世代", "金鑰世代", "Key epoch") +
                                    " ${device.keyEpoch} · " +
                                    DateFormat.getDateTimeInstance()
                                        .format(Date(device.wallTimeEpochMilli)),
                                enabled = !busy && !isSelf && !device.revoked,
                                actionLabel = tr("撤销", "撤銷", "Revoke")
                            ) { revokeTarget = device }
                        }
                        if (currentChannel == SyncChannel.SERVER &&
                            serverDevices.isNotEmpty()
                        ) {
                            Text(
                                tr(
                                    "服务端登记设备（令牌）：撤销后该设备令牌立即失效。",
                                    "伺服器登記裝置（令牌）：撤銷後該裝置令牌立即失效。",
                                    "Server devices (tokens): revoking kills the token at once."
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(
                                    horizontal = 14.dp, vertical = 8.dp
                                )
                            )
                            serverDevices.forEach { device ->
                                SyncRow(
                                    device.name.ifBlank { device.deviceId.take(8) } +
                                        if (device.current) {
                                            "（" + tr("本机", "本機", "this device") + "）"
                                        } else {
                                            ""
                                        },
                                    if (device.revoked) {
                                        tr("令牌已撤销", "令牌已撤銷", "Token revoked")
                                    } else {
                                        tr("令牌有效", "令牌有效", "Token active")
                                    },
                                    enabled = !busy && !device.current &&
                                        !device.revoked,
                                    actionLabel = tr("撤销", "撤銷", "Revoke")
                                ) { revokeServerTarget = device }
                            }
                        }
                        SyncRow(
                            tr("轮换数据密钥", "輪換資料金鑰", "Rotate data key"),
                            tr(
                                "生成新世代密钥、为活跃设备重新包装并重加密远端对象；恢复密钥随之更换。撤销设备后必须轮换才对新数据生效。",
                                "產生新世代金鑰、為活躍裝置重新包裝並重加密遠端物件；恢復金鑰隨之更換。撤銷裝置後必須輪換才對新資料生效。",
                                "New key epoch, re-wrap for active devices, re-encrypt remote objects. Required after revoking a device."
                            ),
                            enabled = !busy
                        ) { rotateConfirm = true }
                    }
                    SyncGroup(tr("渠道迁移", "渠道遷移", "Channel migration")) {
                        SyncRow(
                            tr("迁移到其他渠道", "遷移到其他渠道", "Migrate to another channel"),
                            tr(
                                "暂停旧渠道、复制全部加密对象到新渠道并校验、切换；旧数据保留不删，不整库覆盖。",
                                "暫停舊渠道、複製全部加密物件到新渠道並驗證、切換；舊資料保留不刪，不整庫覆蓋。",
                                "Pause, copy all encrypted objects with verification, switch. Old data is kept."
                            ),
                            enabled = !busy
                        ) { migrateOpen = !migrateOpen }
                        if (migrateOpen) {
                            val target = SyncChannel.fromId(migrateTarget)
                            listOf(
                                SyncChannel.LOCAL,
                                SyncChannel.S3,
                                SyncChannel.WEBDAV
                            ).forEach { option ->
                                ChannelChoiceRow(
                                    name = channelName(option),
                                    subtitle = if (option == currentChannel) {
                                        tr("当前渠道", "目前渠道", "Current channel")
                                    } else {
                                        channelSubtitle(option)
                                    },
                                    selected = target == option,
                                    enabled = !busy && option != currentChannel
                                ) {
                                    migrateTarget = option.id
                                    testMessage = null
                                }
                            }
                            ChannelChoiceRow(
                                name = channelName(SyncChannel.SERVER),
                                subtitle = tr(
                                    "暂不支持迁入：服务端空间 ID 由服务端分配，与现有空间不一致",
                                    "暫不支援遷入：伺服器空間 ID 由伺服器分配，與現有空間不一致",
                                    "Not supported: server space IDs are server-assigned"
                                ),
                                selected = false,
                                enabled = false
                            ) {}
                            if (target != currentChannel) {
                                ChannelForm(target, formState, enabled = !busy)
                                AckRow(ackChecked, !busy) { ackChecked = it }
                                if (target != SyncChannel.LOCAL) {
                                    SyncRow(
                                        tr("连接测试", "連線測試", "Test connection"),
                                        null,
                                        enabled = !busy
                                    ) { testConnection(target) }
                                }
                                testMessage?.let { text ->
                                    Text(
                                        text,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            horizontal = 14.dp, vertical = 8.dp
                                        )
                                    )
                                }
                                SyncRow(
                                    tr("开始迁移", "開始遷移", "Start migration"),
                                    tr(
                                        "迁移前请确保其他设备暂停写入本空间",
                                        "遷移前請確保其他裝置暫停寫入本空間",
                                        "Make sure other devices stop writing first"
                                    ),
                                    enabled = !busy &&
                                        (target != SyncChannel.LOCAL || ackChecked)
                                ) {
                                    if (target == SyncChannel.LOCAL) {
                                        pendingAction = "migrate"
                                        treePicker.launch(null)
                                    } else {
                                        migrateConfirm = true
                                    }
                                }
                            }
                        }
                    }
                    SyncGroup(tr("密钥与空间", "金鑰與空間", "Key & space")) {
                        SyncRow(
                            tr("同步空间 ID", "同步空間 ID", "Sync space ID"),
                            config.spaceId,
                            enabled = false
                        ) {}
                        SyncRow(
                            tr("本机设备 ID", "本機裝置 ID", "This device ID"),
                            status?.deviceId,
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
                            tr("删除本机密钥与渠道凭据，不删除日记", "刪除本機金鑰與渠道憑證，不刪除日記", "Delete local key and channel credentials; diaries stay"),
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
                        visualTransformation = PasswordVisualTransformation(),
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
                    enabled = joinSpaceId.isNotBlank() &&
                        joinRecovery.isNotBlank() && !busy,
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
            onDismissRequest = {
                mergeConfirm = false
                pendingSetup = null
                pendingTree = null
            },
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
                    pendingSetup?.invoke(true)
                    pendingSetup = null
                }) { Text(tr("合并并继续", "合併並繼續", "Merge and continue")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    mergeConfirm = false
                    pendingSetup?.invoke(false)
                    pendingSetup = null
                }) { Text(tr("仅空白加入", "僅空白加入", "Join only if empty")) }
            }
        )
    }
    if (migrateConfirm) {
        val target = SyncChannel.fromId(migrateTarget)
        PaperDialog(
            onDismissRequest = {
                migrateConfirm = false
                pendingTree = null
            },
            title = { Text(tr("确认渠道迁移？", "確認渠道遷移？", "Confirm migration?")) },
            text = {
                Text(
                    tr(
                        "将暂停当前渠道（${channelName(currentChannel)}）调度，把全部加密对象复制到${channelName(target)}并逐个校验，校验通过才切换。旧渠道数据保留不删；目标已有同名不同内容对象时会中止且不覆盖。迁移期间请勿在其他设备写入本空间。",
                        "將暫停目前渠道（${channelName(currentChannel)}）排程，把全部加密物件複製到${channelName(target)}並逐個驗證，驗證通過才切換。舊渠道資料保留不刪；目標已有同名不同內容物件時會中止且不覆蓋。遷移期間請勿在其他裝置寫入本空間。",
                        "Pause the current channel, copy all encrypted objects with per-object verification, then switch. Old data is kept; conflicting target objects abort without overwriting."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    migrateConfirm = false
                    if (target == SyncChannel.LOCAL) {
                        finishLocalSetup(confirmMerge = false)
                    } else {
                        run { executeMigration(target, null) }
                    }
                }) { Text(tr("开始迁移", "開始遷移", "Migrate")) }
            },
            dismissButton = {
                TextButton(onClick = {
                    migrateConfirm = false
                    pendingTree = null
                }) { Text(tr("取消", "取消", "Cancel")) }
            }
        )
    }
    revokeTarget?.let { device ->
        PaperDialog(
            onDismissRequest = { revokeTarget = null },
            title = { Text(tr("撤销这台设备？", "撤銷這台裝置？", "Revoke this device?")) },
            text = {
                Text(
                    tr(
                        "设备 ${device.deviceId.take(8)}… 将被记为已撤销，其包装密钥对象被删除，诚实客户端会停止同步。但它已持有的旧密钥仍能解密旧密文：撤销后必须轮换数据密钥，并在渠道侧吊销它的凭据（如服务端令牌、应用密码），才对新数据真正生效。",
                        "裝置 ${device.deviceId.take(8)}… 將被記為已撤銷，其包裝金鑰物件被刪除，誠實用戶端會停止同步。但它已持有的舊金鑰仍能解密舊密文：撤銷後必須輪換資料金鑰，並在渠道側吊銷它的憑證，才對新資料真正生效。",
                        "The device is marked revoked and its wrapped key deleted. Its old key can still decrypt old ciphertext: rotate the data key and revoke its channel credentials afterwards."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    revokeTarget = null
                    run {
                        val spaceId = config.spaceId ?: return@run null
                        val (adapter, dataKey, previousKey) =
                            currentAdapterAndKeys()
                        try {
                            SyncKeyLifecycle.revokeDevice(
                                adapter, spaceId, device.deviceId,
                                device.publicKeyBase64, dataKey,
                                SyncSpaceKeys(context).keyEpoch(spaceId)
                            )
                            withContext(Dispatchers.Main) {
                                devices = devices.map {
                                    if (it.deviceId == device.deviceId) {
                                        it.copy(revoked = true)
                                    } else {
                                        it
                                    }
                                }
                            }
                            "设备已撤销。请立即轮换数据密钥，并在渠道侧吊销该设备凭据。"
                        } finally {
                            SyncCrypto.wipe(dataKey)
                            previousKey?.let { SyncCrypto.wipe(it) }
                        }
                    }
                }) { Text(tr("撤销", "撤銷", "Revoke")) }
            },
            dismissButton = {
                TextButton(onClick = { revokeTarget = null }) {
                    Text(tr("取消", "取消", "Cancel"))
                }
            }
        )
    }
    revokeServerTarget?.let { device ->
        PaperDialog(
            onDismissRequest = { revokeServerTarget = null },
            title = { Text(tr("撤销服务端设备令牌？", "撤銷伺服器裝置令牌？", "Revoke server token?")) },
            text = {
                Text(
                    tr(
                        "设备「${device.name}」的令牌将立即失效，无法再访问服务端。数据密钥撤销与轮换需另行在设备列表中操作。",
                        "裝置「${device.name}」的令牌將立即失效，無法再存取伺服器。資料金鑰撤銷與輪換需另行在裝置列表中操作。",
                        "This device token stops working immediately. Key revocation/rotation are separate steps."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    revokeServerTarget = null
                    run {
                        val spaceId = config.spaceId ?: return@run null
                        val params = SyncChannelParams.fromConfig(config)
                        val credentials = SyncCredentialStore(context)
                            .load(spaceId, SyncChannel.SERVER)
                        val token = credentials[SyncCredentialKeys.SERVER_TOKEN]
                            ?: throw SyncException.Permanent("尚未保存服务端令牌")
                        ServerSyncAdapter.revokeDevice(
                            baseUrl = params.serverBaseUrl,
                            token = token,
                            deviceId = device.deviceId,
                            allowInsecureHttp = params.serverAllowInsecureHttp,
                            connectTimeoutMs = params.connectTimeoutMs,
                            readTimeoutMs = params.readTimeoutMs
                        )
                        withContext(Dispatchers.Main) {
                            serverDevices = serverDevices.map {
                                if (it.deviceId == device.deviceId) {
                                    it.copy(revoked = true)
                                } else {
                                    it
                                }
                            }
                        }
                        "服务端设备令牌已撤销。"
                    }
                }) { Text(tr("撤销", "撤銷", "Revoke")) }
            },
            dismissButton = {
                TextButton(onClick = { revokeServerTarget = null }) {
                    Text(tr("取消", "取消", "Cancel"))
                }
            }
        )
    }
    if (rotateConfirm) {
        PaperDialog(
            onDismissRequest = { rotateConfirm = false },
            title = { Text(tr("轮换数据密钥？", "輪換資料金鑰？", "Rotate data key?")) },
            text = {
                Text(
                    tr(
                        "将生成新世代数据密钥，为全部活跃设备重新包装，推进轮换清单，并重加密远端对象。恢复密钥随之更换，请保存新恢复密钥。其他活跃设备下次同步时凭设备私钥自动取得新密钥；已撤销设备取不到新密钥。",
                        "將產生新世代資料金鑰，為全部活躍裝置重新包裝，推進輪換清單，並重加密遠端物件。恢復金鑰隨之更換，請保存新恢復金鑰。其他活躍裝置下次同步時憑裝置私鑰自動取得新金鑰；已撤銷裝置取不到新金鑰。",
                        "A new key epoch is published and remote objects re-encrypted. Save the new recovery key. Active devices fetch the new key automatically; revoked ones cannot."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    rotateConfirm = false
                    run {
                        val spaceId = config.spaceId ?: return@run null
                        val deviceId = status?.deviceId
                            ?: throw SyncException.Permanent("本机设备身份缺失")
                        val (adapter, dataKey, previousKey) =
                            currentAdapterAndKeys()
                        SyncCrypto.wipe(dataKey)
                        previousKey?.let { SyncCrypto.wipe(it) }
                        val result = SyncDeviceOperations.rotate(
                            adapter, spaceId, deviceId,
                            SyncSpaceKeys(context), store.openSyncReplica()
                        )
                        withContext(Dispatchers.Main) {
                            recoveryShown = result.recoveryKey
                        }
                        buildString {
                            append("密钥已轮换到世代 ${result.newEpoch}，")
                            append("重加密对象 ${result.reencryptedObjects} 个。")
                            append("请保存弹窗中的新恢复密钥，旧恢复密钥已失效。")
                            result.reencryptError?.let {
                                append("重加密未完全完成：$it")
                                append("（旧密钥保留为上一世代，可稍后再次轮换或重跑）")
                            }
                        }
                    }
                }) { Text(tr("轮换", "輪換", "Rotate")) }
            },
            dismissButton = {
                TextButton(onClick = { rotateConfirm = false }) {
                    Text(tr("取消", "取消", "Cancel"))
                }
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
                        "将删除本机同步密钥与渠道凭据并停止同步（服务端渠道会尽力撤销本机令牌）。日记不删除；没有恢复密钥将无法重新加入该空间。",
                        "將刪除本機同步金鑰與渠道憑證並停止同步（伺服器渠道會盡力撤銷本機令牌）。日記不刪除；沒有恢復金鑰將無法重新加入該空間。",
                        "The local sync key and channel credentials are deleted (server token revoked best-effort). Diaries stay; without the recovery key you cannot rejoin."
                    )
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    forgetConfirm = false
                    run {
                        val spaceId = config.spaceId
                        SyncScheduler.cancelAll(context)
                        if (spaceId != null &&
                            currentChannel == SyncChannel.SERVER
                        ) {
                            runCatching {
                                val params = SyncChannelParams.fromConfig(config)
                                val credentials = SyncCredentialStore(context)
                                    .load(spaceId, SyncChannel.SERVER)
                                val adapter = SyncChannels.buildAdapter(
                                    context, SyncChannel.SERVER, params,
                                    credentials, spaceId, null
                                ) as ServerSyncAdapter
                                adapter.revokeCurrentDevice()
                            }
                        }
                        if (spaceId != null) {
                            SyncSpaceKeys(context).forgetSpace(spaceId)
                            SyncCredentialStore(context).deleteAll(spaceId)
                        }
                        if (currentChannel == SyncChannel.LOCAL) {
                            SafSyncAdapter.releasePersistable(
                                context, config.treeUri
                            )
                        }
                        config.clearSpace()
                        withContext(Dispatchers.Main) {
                            devices = emptyList()
                            serverDevices = emptyList()
                            devicesLoaded = false
                            formState.clearSecrets()
                        }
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
private fun channelName(channel: SyncChannel): String = when (channel) {
    SyncChannel.LOCAL -> tr("本地目录", "本機目錄", "Local folder")
    SyncChannel.SERVER -> tr("自建服务器", "自建伺服器", "Self-hosted server")
    SyncChannel.S3 -> "S3"
    SyncChannel.WEBDAV -> "WebDAV"
}

@Composable
private fun channelSubtitle(channel: SyncChannel): String = when (channel) {
    SyncChannel.LOCAL -> tr(
        "目录存放加密对象；仅单写者降级",
        "目錄存放加密物件；僅單寫者降級",
        "Encrypted objects in a folder; single-writer only"
    )
    SyncChannel.SERVER -> tr(
        "自部署同步服务；支持多设备写入",
        "自部署同步服務；支援多裝置寫入",
        "Self-deployed service; multi-device writes"
    )
    SyncChannel.S3 -> tr(
        "S3 兼容对象存储；能力靠连接测试实测",
        "S3 相容物件儲存；能力靠連線測試實測",
        "S3-compatible storage; capabilities probed"
    )
    SyncChannel.WEBDAV -> tr(
        "Nextcloud/坚果云等；能力靠连接测试实测",
        "Nextcloud/堅果雲等；能力靠連線測試實測",
        "Nextcloud/Jianguoyun etc.; capabilities probed"
    )
}

@Composable
private fun ChannelChoiceRow(
    name: String,
    subtitle: String?,
    selected: Boolean,
    enabled: Boolean,
    action: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = 53.dp)
            .clickable(enabled = enabled) { action() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RadioButton(
            selected = selected,
            onClick = action,
            enabled = enabled
        )
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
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
    }
}

@Composable
private fun AckRow(checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange, enabled = enabled)
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(
                tr(
                    "确认单写者降级",
                    "確認單寫者降級",
                    "Confirm single-writer mode"
                ),
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                tr(
                    "渠道能力不足以多设备同时写入时，确认同一时间只有一台设备写入本空间，其他设备等同步完成后再写。能力实测完整时此确认不生效。",
                    "渠道能力不足以多裝置同時寫入時，確認同一時間只有一台裝置寫入本空間，其他裝置等同步完成後再寫。能力實測完整時此確認不生效。",
                    "If the channel cannot support simultaneous writes, confirm only one device writes at a time."
                ),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun JoinFields(
    spaceId: String,
    onSpaceId: (String) -> Unit,
    recovery: String,
    onRecovery: (String) -> Unit,
    enabled: Boolean
) {
    Column(
        Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        OutlinedTextField(
            value = spaceId,
            onValueChange = onSpaceId,
            label = { Text(tr("同步空间 ID", "同步空間 ID", "Sync space ID")) },
            singleLine = true,
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = recovery,
            onValueChange = onRecovery,
            label = { Text(tr("恢复密钥", "恢復金鑰", "Recovery key")) },
            visualTransformation = PasswordVisualTransformation(),
            enabled = enabled,
            modifier = Modifier.fillMaxWidth()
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
    actionLabel: String? = null,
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
                Text(actionLabel ?: tr("打开", "開啟", "Open"))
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
