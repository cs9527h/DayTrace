package io.daytrace.app

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import io.daytrace.app.sync.AppearancePayload
import io.daytrace.app.sync.DeviceRegistration
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.ServerDevice
import io.daytrace.app.sync.ServerSpace
import io.daytrace.app.sync.ServerSyncAdapter
import io.daytrace.app.sync.StampPayload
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
 * 未加入空间时走三步向导：选渠道 → 登录 → 完成（创建/加入空间），
 * 每步只显示当前步内容。向导只显示加密网盘渠道 OneDrive / S3 /
 * WebDAV；自建服务器入口已去掉、本地目录写入暂停，两者代码与
 * 已加入
 * 空间的状态/编辑/设备/退出路径保留。渠道配置、
 * 测试连接（能力探测）、创建/加入空间、凭据 Keystore 加密存储、
 * 设备登记/撤销、密钥轮换在此接线；未实现渠道不出现、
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
    // 向导选中渠道经净化：旧配置/保存状态里的 server 不进向导。
    var selectedChannel by rememberSaveable {
        mutableStateOf(syncWizardChannel(config.channelId).id)
    }
    val formState = remember {
        ChannelFormState(SyncChannelParams.fromConfig(config))
    }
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
    // 未加入空间时的向导步：0 选渠道 → 1 登录 → 2 完成。已加入不显示向导。
    var wizardStep by rememberSaveable { mutableIntStateOf(0) }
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
    BackHandler {
        if (busy) return@BackHandler
        if (config.spaceId == null && wizardStep > 0) wizardStep-- else close()
    }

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

    // channel 只用于未加入向导，必须净化（退出 server 空间后
    // 同一会话内 selectedChannel 仍可能是 server）；已加入空间
    // 用 currentChannel 原样保留，含 server / local。
    val channel = syncWizardChannel(selectedChannel)
    val currentChannel = SyncChannel.fromId(config.channelId)
    val joined = config.spaceId != null

    /**
     * OneDrive 凭据来源：暂存令牌（刚登录/重新登录）优先于已保存
     * 凭据；探测中令牌刷新轮换会写回暂存，保存前须经此重读，
     * 避免把已被服务端作废的旧 refresh token 存进空间凭据。
     */
    fun credentialSource(
        target: SyncChannel,
        fallback: Map<String, String>
    ): Map<String, String> {
        if (target != SyncChannel.ONEDRIVE) return fallback
        val staged = OneDriveAuthStaging.stagedTokens(context)
        return if (staged != null) oneDriveTokensToCredentials(staged) else fallback
    }

    /** 打开系统浏览器完成 Microsoft 登录（PKCE，回调见 OneDriveAuthActivity）。 */
    fun startOneDriveLogin() {
        scope.launch {
            try {
                val url = withContext(Dispatchers.IO) {
                    OneDriveAuthStaging.begin(context)
                }
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = "无法打开浏览器登录 OneDrive：" + (e.message ?: "请重试")
            }
        }
    }

    /** 同步 OneDrive 登录状态到表单，并取走回调记录的登录错误。 */
    fun refreshOneDriveState() {
        val staged = OneDriveAuthStaging.hasStagedTokens(context)
        val spaceId = config.spaceId
        val saved = spaceId != null && currentChannel == SyncChannel.ONEDRIVE &&
            SyncCredentialStore(context).has(spaceId, SyncChannel.ONEDRIVE)
        formState.oneDriveLoggedIn = staged || saved
        OneDriveAuthStaging.takeLastError(context)?.let { message = it }
    }
    LaunchedEffect(revision) { refreshOneDriveState() }
    // 观察者只注册一次，经 rememberUpdatedState 拿到最新闭包，
    // 避免 currentChannel 等组合状态过期。
    val latestRefresh by rememberUpdatedState { refreshOneDriveState() }
    DisposableEffect(context) {
        val activity = context as? androidx.activity.ComponentActivity
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) latestRefresh()
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose { activity?.lifecycle?.removeObserver(observer) }
    }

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

    fun finishLocalSetup(confirmMerge: Boolean) {
        val uri = pendingTree ?: return
        val action = pendingAction
        pendingTree = null
        run {
            if (action == "create" || action == "join") throw SyncException.Capability("目录写入已暂停")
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
                    "同步目录已更新。目录写入继续暂停。"
                }
                else -> null
            }
        }
    }

    /** OneDrive/S3/WebDAV 创建/加入：先探测能力，能力不足禁止写入。 */
    fun setupObjectChannel(target: SyncChannel, create: Boolean, confirmMerge: Boolean) {
        run {
            val params = formState.toParams()
            val credentials = formState.credentials(
                target, credentialSource(target, emptyMap())
            )
            val adapter = SyncChannels.buildAdapter(
                context, target, params, credentials, null, null
            )
            val caps = SyncChannels.probe(target, adapter)
            withContext(Dispatchers.Main) {
                testMessage = "测试连接：" + SyncChannels.describe(caps)
            }
            SyncChannels.requireWritable(caps)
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
            // 保存前重读凭据来源：探测中 OneDrive 令牌可能已刷新轮换。
            saveChannelConfig(
                target, spaceId, params,
                formState.credentials(target, credentialSource(target, credentials)),
                null
            )
            if (target == SyncChannel.ONEDRIVE) {
                OneDriveAuthStaging.clearStagedTokens(context)
            }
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

    /** 测试连接：只探测不保存（服务端只查 /v1/meta，不登录）。 */
    fun testConnection(target: SyncChannel) {
        run {
            val params = formState.toParams()
            val result = when (target) {
                SyncChannel.LOCAL -> "本地目录无需测试连接，创建/加入时选择目录。"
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
                SyncChannel.S3, SyncChannel.WEBDAV, SyncChannel.ONEDRIVE -> {
                    val spaceId = config.spaceId
                    val existing = if (joined && spaceId != null) {
                        SyncCredentialStore(context).load(spaceId, target)
                    } else {
                        emptyMap()
                    }
                    val adapter = SyncChannels.buildAdapter(
                        context, target, params,
                        formState.credentials(
                            target, credentialSource(target, existing)
                        ),
                        spaceId, null
                    )
                    val caps = SyncChannels.probe(target, adapter)
                    "测试连接：" + SyncChannels.describe(caps) +
                        if (caps.supportsMultiDeviceWrite()) ""
                        else "。能力不足：${SyncChannels.describeMissing(caps)}，" +
                            "禁止写入。"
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
            var credentials = formState.credentials(
                currentChannel, credentialSource(currentChannel, existing)
            )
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
                            "暂不支持跨渠道迁移"
                    )
                }
            }
            config.putChannelParams(params.toMap())
            // 保存前重读凭据来源：探测中 OneDrive 令牌可能已刷新轮换。
            val latest = formState.credentials(
                currentChannel, credentialSource(currentChannel, credentials)
            )
            if (latest.isNotEmpty()) {
                SyncCredentialStore(context)
                    .save(spaceId, currentChannel, latest)
            }
            if (currentChannel == SyncChannel.ONEDRIVE) {
                OneDriveAuthStaging.clearStagedTokens(context)
            }
            withContext(Dispatchers.Main) {
                formState.clearSecrets()
                testMessage = "已保存。测试连接：" + SyncChannels.describe(caps)
            }
            "渠道配置已保存，同步前会再次探测。"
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
        SyncChannels.requireWritable(caps)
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
            PreferencesHeader(tr("网盘同步", "網盤同步", "Cloud sync")) {
                if (!busy) close()
            }
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(bottom = 40.dp)
            ) {
                Text(
                    tr(
                        "日记先加密再上传，网盘里只有密文。同步仍在测试，加密未经独立安全审查。",
                        "日記先加密再上傳，網盤裡只有密文。同步仍在測試，加密未經獨立安全審查。",
                        "Entries are encrypted before upload; only ciphertext reaches your cloud. Sync is still in testing and encryption is not independently reviewed."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 21.dp, vertical = 10.dp)
                )
                if (joined) SyncGroup(tr("状态", "狀態", "Status")) {
                    SyncRow(
                        tr("同步开关", "同步開關", "Sync"),
                        when {
                            !joined -> tr("尚未加入同步空间", "尚未加入同步空間", "No sync space yet")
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
                            tr("同步网盘", "同步網盤", "Cloud"),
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
                            tr("还没同步的", "還沒同步的", "Waiting to sync"),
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
                                tr("在渠道设置中重新选择目录", "在渠道設定中重新選擇目錄", "Re-choose the folder in channel settings"),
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
                    WizardSteps(wizardStep)
                    if (wizardStep == 0) {
                    SyncGroup(tr("选择网盘", "選擇網盤", "Choose cloud")) {
                        syncWizardChannels.forEach { option ->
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
                        Text(
                            tr(
                                "百度网盘、115 暂不支持。",
                                "百度網盤、115 暫不支援。",
                                "Baidu Netdisk and 115 aren't supported yet."
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                        )
                    }
                    SyncGroup(tr("下一步", "下一步", "Next")) {
                        SyncRow(
                            tr("下一步", "下一步", "Next"),
                            channelName(channel),
                            enabled = !busy,
                            actionLabel = tr("继续", "繼續", "Continue")
                        ) { wizardStep = 1 }
                    }
                    }
                    if (wizardStep == 1) {
                    SyncGroup(
                        tr("登录", "登入", "Log in") +
                            " · " + channelName(channel)
                    ) {
                        ChannelForm(
                            channel, formState, enabled = !busy,
                            onOneDriveLogin = { startOneDriveLogin() }
                        )
                        if (channel != SyncChannel.LOCAL) {
                            SyncRow(
                                tr("测试连接", "測試連線", "Test connection"),
                                tr(
                                    "先确认能不能连上，不保存密码",
                                    "先確認能不能連上，不儲存密碼",
                                    "Checks the connection first; saves nothing"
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
                        val missing = channelLoginMissing(channel, formState)
                        if (missing.isNotEmpty()) {
                            var missingText = tr("还差：", "還差：", "Still needed: ")
                            for ((index, key) in missing.withIndex()) {
                                if (index > 0) missingText += "、"
                                missingText += loginMissingLabel(key)
                            }
                            Text(
                                missingText,
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(
                                    horizontal = 14.dp, vertical = 8.dp
                                )
                            )
                        }
                    }
                    SyncGroup(tr("下一步", "下一步", "Next")) {
                        SyncRow(
                            tr("上一步", "上一步", "Back"),
                            null,
                            enabled = !busy,
                            actionLabel = tr("返回", "返回", "Back")
                        ) { wizardStep = 0 }
                        SyncRow(
                            tr("下一步", "下一步", "Next"),
                            if (channel == SyncChannel.WEBDAV) {
                                tr(
                                    "WebDAV 目前只能测试连接",
                                    "WebDAV 目前只能測試連線",
                                    "WebDAV can only test the connection for now"
                                )
                            } else {
                                tr(
                                    "第一次用就创建，换手机就加入",
                                    "第一次用就建立，換手機就加入",
                                    "Create the first time, join on a new phone"
                                )
                            },
                            enabled = !busy &&
                                channelLoginMissing(channel, formState).isEmpty(),
                            actionLabel = tr("继续", "繼續", "Continue")
                        ) { wizardStep = 2 }
                    }
                    }
                    if (wizardStep == 2) {
                    SyncGroup(tr("完成", "完成", "Finish")) {
                        // channel 经净化只可能是 OneDrive / S3 / WebDAV；
                        // LOCAL / SERVER 分支保留代码但向导不可达，
                        // 已加入用户走下方 joined 区，不受影响。
                        when (channel) {
                            SyncChannel.LOCAL -> Unit
                            SyncChannel.WEBDAV -> Text(
                                tr("这个 WebDAV 服务还不能保证多台设备同时写入不出错，所以暂不开放同步，只能测试连接。", "這個 WebDAV 服務還不能保證多台裝置同時寫入不出錯，所以暫不開放同步，只能測試連線。", "This WebDAV service can't yet guarantee safe writes from several devices, so sync stays off; you can still test the connection."),
                                modifier = Modifier.padding(14.dp),
                                style = MaterialTheme.typography.bodySmall
                            )
                            SyncChannel.S3, SyncChannel.ONEDRIVE -> {
                                SyncRow(
                                    tr("第一次同步", "第一次同步", "First sync"),
                                    tr(
                                        "会生成恢复密钥，换手机时要用",
                                        "會產生恢復金鑰，換手機時要用",
                                        "Creates a recovery key for your next phone"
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
                                    tr("加入已有同步", "加入已有同步", "Join existing sync"),
                                    tr(
                                        "填第一台手机上的同步编号和恢复密钥",
                                        "填第一台手機上的同步編號和恢復金鑰",
                                        "Enter the sync ID and recovery key from your first phone"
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
                                                    "新空间名称",
                                                    "新空間名稱",
                                                    "New space name"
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
                                        "生成恢复密钥；服务端只存密文",
                                        "產生恢復金鑰；伺服器只存密文",
                                        "Creates a recovery key; server stores ciphertext only"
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
                                        "先选空间，再加入",
                                        "先選空間，再加入",
                                        "Pick a space, then join"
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
                                        "需恢复密钥才能解密",
                                        "需恢復金鑰才能解密",
                                        "Recovery key required to decrypt"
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
                    SyncGroup(tr("上一步", "上一步", "Back")) {
                        SyncRow(
                            tr("上一步", "上一步", "Back"),
                            channelName(channel),
                            enabled = !busy,
                            actionLabel = tr("返回", "返回", "Back")
                        ) { wizardStep = 1 }
                    }
                    }
                }
                if (joined) {
                    SyncGroup(tr("自动同步", "自動同步", "Automatic sync")) {
                        SyncRow(
                            tr("自动同步", "自動同步", "Automatic sync"),
                            tr("保存后触发，并定期检查", "儲存後觸發，並定期檢查", "On save and periodically"),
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
                                tr("本地目录不联网，仍等非计量网络", "本機目錄不聯網，仍等非計量網路", "Local folder: no network, still waits for unmetered")
                            } else {
                                tr("仅非计量网络自动同步", "僅非計量網路自動同步", "Auto-sync on unmetered networks only")
                            },
                            checked = config.wifiOnly,
                            enabled = !busy
                        ) {
                            config.wifiOnly = !config.wifiOnly
                            SyncScheduler.updatePeriodic(context)
                            revision++
                        }
                    }
                    SyncGroup(tr("网盘设置", "網盤設定", "Cloud settings")) {
                        SyncRow(
                            tr("修改网盘账号", "修改網盤帳號", "Change cloud account"),
                            channelName(currentChannel) + tr(
                                "；凭据留空保留",
                                "；憑證留空保留",
                                "; blank secrets kept"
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
                                        "留空保留已保存值",
                                        "留空保留已儲存值",
                                        "Blank keeps saved value"
                                    ),
                                    onOneDriveLogin = { startOneDriveLogin() }
                                )
                                if (currentChannel == SyncChannel.SERVER) {
                                    Text(
                                        tr(
                                            "填密码保存将重新登录并刷新令牌；留空只改参数并校验现有令牌。",
                                            "填密碼儲存將重新登入並刷新令牌；留空只改參數並驗證現有令牌。",
                                            "With a password, saving re-logs in and refreshes the token; blank keeps and verifies it."
                                        ),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onSurfaceVariant,
                                        modifier = Modifier.padding(
                                            horizontal = 14.dp, vertical = 4.dp
                                        )
                                    )
                                }
                                SyncRow(
                                    tr("测试连接", "測試連線", "Test connection"),
                                    null,
                                    enabled = !busy
                                ) { testConnection(currentChannel) }
                                SyncRow(
                                    tr("保存", "儲存", "Save"),
                                    tr(
                                        "先探测，失败不保存",
                                        "先探測，失敗不儲存",
                                        "Probes first; failure saves nothing"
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
                    SyncGroup(tr("已登录设备", "已登入裝置", "Signed-in devices")) {
                        SyncRow(
                            tr("加载设备列表", "載入裝置列表", "Load devices"),
                            tr(
                                "登记本机并列出设备（需渠道可达）",
                                "登記本機並列出裝置（需渠道可達）",
                                "Register this device and list devices"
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
                                    "服务端令牌：撤销后立即失效。",
                                    "伺服器令牌：撤銷後立即失效。",
                                    "Server tokens: revocation takes effect at once."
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
                                "新世代密钥，重加密远端对象，恢复密钥更换。撤销设备后必须轮换。",
                                "新世代金鑰，重加密遠端物件，恢復金鑰更換。撤銷裝置後必須輪換。",
                                "New key epoch; remote objects re-encrypted, recovery key changes. Required after revoking a device."
                            ),
                            enabled = !busy
                        ) { rotateConfirm = true }
                    }
                    SyncGroup(tr("恢复密钥", "恢復金鑰", "Recovery key")) {
                        SyncRow(
                            tr("同步编号", "同步編號", "Sync ID"),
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
                            tr("等同密钥，请勿截图或外发", "等同金鑰，請勿截圖或外傳", "As sensitive as the key — don't screenshot or share"),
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
                            tr("暂停后台任务，保留数据与密钥", "暫停背景工作，保留資料與金鑰", "Pauses background work; data and key stay"),
                            enabled = !busy
                        ) { stopConfirm = true }
                        SyncRow(
                            tr("断开同步", "斷開同步", "Disconnect sync"),
                            tr("删除本机密钥与凭据，不删日记", "刪除本機金鑰與憑證，不刪日記", "Deletes local key and credentials; diaries stay"),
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
                                    store.resolveSyncConflict(conflict.entityId, payload, conflict)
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
            title = { Text(tr("加入已有同步", "加入已有同步", "Join existing sync")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = joinSpaceId,
                        onValueChange = { joinSpaceId = it },
                        label = { Text(tr("同步编号", "同步編號", "Sync ID")) },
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
                            "恢复密钥仅本机校验，不上传、不入日志。",
                            "恢復金鑰僅本機驗證，不上傳、不入記錄。",
                            "Checked only on this device; never uploaded or logged."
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
                        "本机已有日记将作为初始内容加入；空白设备直接加入。不删本机数据。",
                        "本機已有日記將作為初始內容加入；空白裝置直接加入。不刪本機資料。",
                        "Existing diaries join as initial content; empty devices join directly. Nothing local is deleted."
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
    revokeTarget?.let { device ->
        PaperDialog(
            onDismissRequest = { revokeTarget = null },
            title = { Text(tr("撤销这台设备？", "撤銷這台裝置？", "Revoke this device?")) },
            text = {
                Text(
                    tr(
                        "设备 ${device.deviceId.take(8)}… 将被撤销，包装密钥删除。旧密钥仍可解密旧密文：须轮换数据密钥，并在渠道侧吊销其凭据（如服务端令牌、应用密码），新数据才受保护。",
                        "裝置 ${device.deviceId.take(8)}… 將被撤銷，包裝金鑰刪除。舊金鑰仍可解密舊密文：須輪換資料金鑰，並在渠道側撤銷其憑證，新資料才受保護。",
                        "This device will be revoked and its wrapped key deleted. Its old key still decrypts old ciphertext — rotate the data key and revoke its channel credentials to protect new data."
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
                        "「${device.name}」的令牌立即失效。密钥撤销与轮换需另行操作。",
                        "「${device.name}」的令牌立即失效。金鑰撤銷與輪換需另行操作。",
                        "This token stops working at once. Key revocation/rotation are separate steps."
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
                        "将生成新世代密钥并重加密远端对象，恢复密钥随之更换，请保存新密钥。活跃设备下次同步自动取得新密钥；已撤销设备取不到。",
                        "將產生新世代金鑰並重加密遠端物件，恢復金鑰隨之更換，請保存新金鑰。活躍裝置下次同步自動取得新金鑰；已撤銷裝置取不到。",
                        "A new key epoch re-encrypts remote objects; save the new recovery key. Active devices get the new key on next sync; revoked ones don't."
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
                            "请离线保存。恢复密钥与本机密钥都丢失时，同步数据无法解密。",
                            "請離線保存。恢復金鑰與本機金鑰都遺失時，同步資料無法解密。",
                            "Store it offline. If both it and the device key are lost, synced data can't be decrypted."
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
                        "暂停同步并取消后台任务；日记、空间与密钥保留，可重新开启。",
                        "暫停同步並取消背景工作；日記、空間與金鑰保留，可重新開啟。",
                        "Sync pauses and background work is cancelled; diaries, space and key stay."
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
            title = { Text(tr("断开同步？", "斷開同步？", "Disconnect sync?")) },
            text = {
                Text(
                    tr(
                        "删除本机密钥与渠道凭据并停止同步（服务端令牌尽力撤销）。日记保留；无恢复密钥无法重新加入。",
                        "刪除本機金鑰與渠道憑證並停止同步（伺服器令牌盡力撤銷）。日記保留；無恢復金鑰無法重新加入。",
                        "Deletes the local key and credentials and stops sync (server token revoked best-effort). Diaries stay; without the recovery key you can't rejoin."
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
                        // 暂存令牌一并清除，不留无主凭据。
                        OneDriveAuthStaging.clearStagedTokens(context)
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
                            formState.oneDriveLoggedIn = false
                            // 回到向导第一步；server / local 退出后
                            // 净化为默认网盘渠道，不再显示其入口，
                            // OneDrive / S3 / WebDAV 保留原选中方便重新加入。
                            selectedChannel =
                                syncWizardChannel(currentChannel.id).id
                            wizardStep = 0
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
private fun WizardSteps(step: Int) {
    val colors = MaterialTheme.colorScheme
    val labels = listOf(
        tr("1 选择网盘", "1 選擇網盤", "1 Cloud"),
        tr("2 登录", "2 登入", "2 Log in"),
        tr("3 完成", "3 完成", "3 Finish")
    )
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 21.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        labels.forEachIndexed { index, label ->
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (index == step) FontWeight.SemiBold else FontWeight.Normal,
                color = if (index == step) colors.primary else colors.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun loginMissingLabel(key: String): String = when (key) {
    "serverUrl" -> tr("服务地址", "服務地址", "server URL")
    "davUrl" -> tr("WebDAV 地址", "WebDAV 地址", "WebDAV URL")
    "endpoint" -> tr("端点", "端點", "endpoint")
    "region" -> tr("区域", "區域", "region")
    "bucket" -> tr("存储桶", "儲存桶", "bucket")
    "accessKeyId" -> tr("访问密钥 ID", "存取金鑰 ID", "access key ID")
    "secret" -> tr("访问密钥 Secret", "存取金鑰 Secret", "secret key")
    "appPassword" -> tr("应用密码", "應用密碼", "app password")
    "password" -> tr("密码", "密碼", "password")
    "oneDriveLogin" -> tr("登录 Microsoft 账号", "登入 Microsoft 帳號", "Microsoft sign-in")
    else -> tr("用户名", "使用者名稱", "username")
}

@Composable
private fun channelName(channel: SyncChannel): String = when (channel) {
    SyncChannel.LOCAL -> tr("本地目录", "本機目錄", "Local folder")
    SyncChannel.SERVER -> tr("自建服务器", "自建伺服器", "Self-hosted server")
    SyncChannel.S3 -> "S3"
    SyncChannel.WEBDAV -> "WebDAV"
    SyncChannel.ONEDRIVE -> "OneDrive"
}

@Composable
private fun channelSubtitle(channel: SyncChannel): String = when (channel) {
    SyncChannel.LOCAL -> tr(
        "目录写入已暂停",
        "目錄寫入已暫停",
        "Folder writes paused"
    )
    SyncChannel.SERVER -> tr(
        "自部署服务 · 多设备写入",
        "自部署服務 · 多裝置寫入",
        "Self-hosted · Multi-device writes"
    )
    SyncChannel.S3 -> tr(
        "适合 R2、MinIO 等对象存储",
        "適合 R2、MinIO 等物件儲存",
        "For R2, MinIO and similar storage"
    )
    SyncChannel.WEBDAV -> tr(
        "坚果云、Nextcloud、NAS · 暂只能测试",
        "堅果雲、Nextcloud、NAS · 暫只能測試",
        "Jianguoyun, Nextcloud, NAS · Test only for now"
    )
    SyncChannel.ONEDRIVE -> tr(
        "用 Microsoft 账号登录",
        "用 Microsoft 帳號登入",
        "Sign in with a Microsoft account"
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
            label = { Text(tr("同步编号", "同步編號", "Sync ID")) },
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
        style = MaterialTheme.typography.titleSmall
    )
    Column(
        Modifier.fillMaxWidth().padding(horizontal = JournalStyle.pageInset)
            .clip(JournalStyle.group).background(colors.surface)
            .border(JournalStyle.rule, colors.outlineVariant.copy(alpha = .4f), JournalStyle.group),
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
                "ENTRY" -> tr("日记多设备冲突", "日記多裝置衝突", "Entry changed on multiple devices")
                "STAMP" -> tr("同日邮票不一致", "同日郵票不一致", "Same-day stamp mismatch")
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
