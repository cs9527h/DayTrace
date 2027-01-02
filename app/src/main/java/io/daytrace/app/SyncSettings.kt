package io.daytrace.app

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.semantics.Role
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
    var formState by remember { mutableStateOf(ChannelFormState(SyncChannelParams.fromConfig(config))) }
    var more by rememberSaveable { mutableStateOf(false) }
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
    var addingChannel by rememberSaveable { mutableStateOf(false) }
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
    DisposableEffect(context) {
        val prefs = context.getSharedPreferences("sync_experiment", android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == "targets_v1") refresh()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    fun goBack() {
        if (busy) return
        when {
            (config.spaceId == null || addingChannel) && wizardStep > 0 -> wizardStep--
            addingChannel -> {
                formState = ChannelFormState(SyncChannelParams.fromConfig(config))
                addingChannel = false
            }
            else -> close()
        }
    }
    BackHandler { goBack() }

    fun run(action: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                message = withContext(Dispatchers.IO) { action() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                message = syncProblemText(
                    e,
                    if (config.spaceId != null) SyncChannel.fromId(config.channelId)
                    else syncWizardChannel(selectedChannel)
                )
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
                message = "无法打开微软登录页，请检查浏览器后重试。"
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
        // 多网盘并行：登记为目标，不覆盖其他已启用网盘。
        config.upsertTarget(SyncTarget(
            id = SyncTarget.idOf(targetChannel.id, spaceId),
            channelId = targetChannel.id, spaceId = spaceId,
            params = params.toMap(), treeUri = treeUri,
            enabled = true, lastSyncAt = config.lastSyncAt,
            lastError = null,
            plaintextVerifiedFor = config.plaintextVerifiedFor
        ))
        config.activeTargetId = SyncTarget.idOf(targetChannel.id, spaceId)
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
    ): String {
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
        if (spaceId.isNotBlank() && meta.spaceId != spaceId) {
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
                SyncCrypto.spaceFingerprint(dataKey, meta.spaceId)
            if (meta.encryptionConfig != expected) {
                throw SyncException.Permanent(
                    "恢复密钥与该同步空间不匹配（或密钥已轮换，" +
                        "请用最新恢复密钥并确认轮换已完成）"
                )
            }
        } finally {
            SyncCrypto.wipe(dataKey)
        }
        return meta.spaceId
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

    /** 空白加入总用新目录。合并先核对已完成的空间，再拉取和上传。 */
    fun setupObjectChannel(target: SyncChannel, confirmMerge: Boolean) {
        run {
          var stage = "probe"

          try {
            var params = formState.toParams()
            var credentials = formState.credentials(target, credentialSource(target, emptyMap()))
            var previousSpace: String? = null
            var usedFresh = false
            val done = firstPlainSync(confirmMerge, prepare = { fresh ->
                previousSpace?.let { prior ->
                    // A failed first pull may already have refreshed OAuth credentials.
                    credentials = SyncCredentialStore(context).load(prior, target)
                    // Keep valid entries already pulled with previews recoverable.
                    stage = "originals"
                    val missing = store.remoteOnlyPhotoIds()
                    if (missing.isNotEmpty()) {
                        SyncRunner.fetchOriginals(context, missing)
                        credentials = SyncCredentialStore(context).load(prior, target)
                    }
                }
                var selectedId: String? = null
                if (fresh) {
                    usedFresh = true
                    selectedId = "space-" + java.util.UUID.randomUUID()
                    params = params.atFolder(target, SyncSpaceDirectory.folder(selectedId))
                }
                stage = if (fresh) "new-probe" else "probe"
                fun connect(): io.daytrace.app.sync.SyncAdapter {
                    credentials = credentialSource(target, credentials)
                    val adapter = SyncChannels.buildAdapter(context, target, params, credentials, null, null)
                    val caps = SyncChannels.probeCached(config, target, params, credentials,
                        null, null, adapter, force = true)
                    SyncChannels.requireWritable(caps)
                    params = params.withRoute(adapter)
                    return adapter
                }
                var adapter = connect()
                if (!fresh && params == params.atFolder(target, "daytrace/v1")) {
                    stage = "find-space"
                    credentials = credentialSource(target, credentials)
                    selectedId = try {
                        SyncSpaceDirectory.newest(SyncSpaceDirectory.adapter(
                            context, target, params, credentials, null, adapter
                        ))
                    } catch (e: SyncException) {
                        if (!io.daytrace.app.sync.SyncProblem.from(e).incompleteRemote) throw e
                        throw IncompleteSpace(e)
                    }
                    if (selectedId != null) {
                        params = params.atFolder(target, SyncSpaceDirectory.folder(selectedId))
                        adapter = connect()
                    }
                }
                stage = "read-meta"
                val meta = if (fresh) null else try {
                    SyncPlaintext.remoteMeta(adapter)?.also { remote ->
                        if (SyncPlaintext.isLegacyEncrypted(remote) &&
                            !SyncPlaintext.canReadLegacy(context, adapter, remote)) throw IncompleteSpace()
                    }
                } catch (e: SyncException) {
                    if (!io.daytrace.app.sync.SyncProblem.from(e).incompleteRemote) throw e
                    throw IncompleteSpace(e)
                }
                if (!fresh && selectedId != null) {
                    if (meta == null) throw IncompleteSpace()
                    if (meta.spaceId != selectedId) throw SyncException.Permanent("同步空间编号不一致")
                }
                val id = selectedId ?: meta?.spaceId ?: ("space-" + java.util.UUID.randomUUID())
                stage = "join"
                SyncRunner.exclusive {
                    config.targets()
                    val oldId = config.activeTargetId
                    if (oldId != null && config.spaceId != id) {
                        stage = "originals"
                        SyncRunner.retrieve(context, store.remoteOnlyPhotoIds())
                        store.saveSyncTargetSnapshot(oldId)
                    }
                    stage = "join"
                    val targetId = SyncTarget.idOf(target.id, id)
                    if (fresh) store.rebindSyncFresh(id)
                    else if (store.syncStatus().spaceId?.let { it != id } == true) {
                        store.activateSyncTarget(targetId, id)
                    } else store.joinSync(id, appearanceSync = true, confirmMergeExisting = true)
                    credentials = credentialSource(target, credentials)
                    config.lastSyncAt = 0L
                    config.plaintextVerifiedFor = null
                    saveChannelConfig(target, id, params, credentials, null)
                    // 同一账号和目录刚实测过，绑定空间后复用本次能力结果。
                    val scoped = SyncExperimentConfig(context, targetId)
                    scoped.mergePending = !fresh
                    scoped.probeCacheKey = config.probeCacheKey?.let {
                        params.fingerprint(target, id, null) + ":" + it.substringAfterLast(':')
                    }
                    scoped.probeCacheValue = config.probeCacheValue
                    if (previousSpace != null && oldId != null && oldId != targetId) config.removeTarget(oldId)
                }
                previousSpace = id
                if (target == SyncChannel.ONEDRIVE) OneDriveAuthStaging.clearStagedTokens(context)
                withContext(Dispatchers.Main) { formState.connected(params) }
            }, synchronize = { mergeFirst ->
                stage = if (mergeFirst) "merge" else "new-upload"
                SyncRunner.runOnce(context, mergeFirst, config.activeTargetId)
            })
            withContext(Dispatchers.Main) { addingChannel = false }
            when {
                !done.succeeded -> "首次同步未完成，请检查网盘后重试。" +
                    (done.problem?.let { "（" + it.diagnostic(stage) + "）" } ?: "")
                done.conflicts > 0 || done.state == io.daytrace.app.sync.SyncState.CONFLICTED ->
                    "有不同版本的日记需要你确认。"
                done.backgroundPending -> (if (confirmMerge && usedFresh) "旧数据未读全，已另建空间，旧文件保留。" else "") +
                    "已开启同步，剩余 ${done.remaining} 项在后台慢慢传，可以先用日记。"
                else -> (if (confirmMerge && usedFresh) "旧数据未读全，已另建空间，旧文件保留。" else "") +
                    "首次同步完成。上传 ${done.pushed} 条，下载 ${done.pulled} 条。"
            }
          } catch (e: CancellationException) {
            throw e
          } catch (e: Exception) {
            val tagged = "阶段:" + stage + " " + (e.message ?: "同步失败")
            throw when (e) {
                is SyncException.Capability -> SyncException.Capability(tagged, e)
                is SyncException.Integrity -> SyncException.Integrity(tagged, e)
                is SyncException.Transient -> SyncException.Transient(tagged, e)
                else -> SyncException.Permanent(tagged, e)
            }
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
            val caps = SyncChannels.probeCached(
                config, currentChannel, params, credentials,
                spaceId, config.treeUri, adapter, force = true
            )
            SyncChannels.requireWritable(caps)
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
            val resolved = params.withRoute(adapter)
            config.putChannelParams(resolved.toMap())
            config.activeTargetId?.let { id ->
                config.updateTarget(id) { it.copy(params = resolved.toMap(), plaintextVerifiedFor = null) }
                SyncExperimentConfig(context, id).clearProbeCache()
            }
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
                formState.connected(resolved)
                testMessage = null
            }
            "已保存。"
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
                goBack()
            }
            Column(
                Modifier.fillMaxWidth().weight(1f).clipToBounds().verticalScroll(key(joined, wizardStep) { rememberScrollState() })
                    .padding(bottom = 40.dp)
            ) {
                if (!joined || addingChannel) Text(
                    tr(
                        "日记和照片以明文保存在网盘，请保护好账号。",
                        "日記和照片以明文儲存在網盤，請保護好帳號。",
                        "Your cloud account stores readable entries and photos. Keep it secure."
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 21.dp, vertical = 10.dp)
                )
                if (joined && !addingChannel) {
                    SyncGroup(tr("我的网盘", "我的網盤", "My clouds")) {
                        config.targets().forEach { target ->
                            SyncRow(
                                channelName(SyncChannel.fromId(target.channelId)),
                                target.lastError ?: if (target.lastSyncAt == 0L)
                                    tr("尚未同步", "尚未同步", "Not synced yet")
                                else tr("上次同步 ", "上次同步 ", "Last synced ") +
                                    DateFormat.getDateTimeInstance()
                                        .format(Date(target.lastSyncAt)),
                                checked = target.enabled,
                                enabled = !busy
                            ) {
                                config.updateTarget(target.id) { it.copy(enabled = !it.enabled) }
                                config.enabled =
                                    config.targets().any { it.enabled }
                                if (config.enabled) {
                                    SyncScheduler.updatePeriodic(context)
                                    SyncScheduler.enqueueManual(context)
                                } else SyncScheduler.cancelAll(context)
                                revision++
                            }
                        }
                        SyncRow(
                            tr("立即同步", "立即同步", "Sync now"),
                            if (busy) tr("同步中…", "同步中…", "Syncing…") else null,
                            enabled = config.enabled && !busy
                        ) {
                            run {
                                val report = SyncRunner.runOnce(context)
                                when {
                                    report == null -> "请先开启一个网盘"
                                    !report.succeeded -> "部分数据未同步，请查看各网盘状态。"
                                    report.conflicts > 0 -> "有不同版本的日记需要确认。"
                                    report.backgroundPending -> "剩余 ${report.remaining} 项在后台同步。"
                                    report.pushed + report.pulled == 0 -> "日记已是最新。"
                                    else -> "同步完成。上传 ${report.pushed} 条，下载 ${report.pulled} 条。"
                                }
                            }
                        }
                        SyncRow(
                            tr("添加网盘", "新增網盤", "Add cloud"), null,
                            enabled = !busy
                        ) {
                            selectedChannel = syncWizardChannels.first {
                                it != currentChannel
                            }.id
                            formState = ChannelFormState(SyncChannelParams())
                            wizardStep = 0
                            addingChannel = true
                        }
                    }
                }
                if (!joined || addingChannel) {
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
                    }
                    Button(onClick = { wizardStep = 1 }, enabled = !busy,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = JournalStyle.pageInset, vertical = 16.dp)
                            .heightIn(min = 48.dp)) {
                        Text(tr("下一步", "下一步", "Continue"))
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
                        val missing = channelLoginMissing(channel, formState)
                        if (missing.isNotEmpty() && channel != SyncChannel.ONEDRIVE) {
                            var missingText = tr("还需要", "還需要", "Still needed: ")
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
                    Row(Modifier.fillMaxWidth().padding(horizontal = JournalStyle.pageInset, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { wizardStep = 0 }, enabled = !busy,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Text(tr("上一步", "上一步", "Back"))
                        }
                        Button(onClick = { wizardStep = 2 },
                            enabled = !busy &&
                                channelLoginMissing(channel, formState).isEmpty(),
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                            Text(tr("下一步", "下一步", "Next"))
                        }
                    }
                    }
                    if (wizardStep == 2) {
                        SyncGroup(channelName(channel)) {
                            Text(tr("下一步可合并网盘日记，也可以只上传本机日记。",
                                    "下一步可合併網盤日記，也可以只上傳本機日記。",
                                    "Next, merge entries from the cloud or start with this phone’s entries only."),
                                modifier = Modifier.padding(14.dp), style = MaterialTheme.typography.bodyMedium)
                        }
                        Row(Modifier.fillMaxWidth().padding(JournalStyle.pageInset),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            OutlinedButton(onClick = { wizardStep = 1 }, enabled = !busy,
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                Text(tr("上一步", "上一步", "Back"))
                            }
                            Button(onClick = { askMerge { confirm -> setupObjectChannel(channel, confirm) } },
                                enabled = !busy && channelLoginMissing(channel, formState).isEmpty(),
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                                Text(tr("开启同步", "開啟同步", "Turn on sync"))
                            }
                        }
                    }
                }
                if (joined && !addingChannel) {
                    SyncRow(tr("更多设置", "更多設定", "More settings"),
                        if (more) tr("收起", "收起", "Collapse") else null) { more = !more }
                }
                if (joined && !addingChannel && more) {
                    if (config.targets().size > 1) SyncGroup(tr("管理账号", "管理帳號", "Manage account")) {
                        config.targets().forEach { target ->
                            ChannelChoiceRow(channelName(SyncChannel.fromId(target.channelId)), null,
                                target.id == config.activeTargetId, !busy) {
                                run {
                                    SyncRunner.exclusive {
                                        if (target.id != config.activeTargetId) {
                                            config.activeTargetId?.let { store.saveSyncTargetSnapshot(it) }
                                            store.activateSyncTarget(target.id, target.spaceId)
                                            config.applyTarget(config.targets().first { it.id == target.id })
                                            withContext(Dispatchers.Main) {
                                                formState = ChannelFormState(SyncChannelParams.fromConfig(config))
                                                editOpen = false
                                            }
                                        }
                                    }
                                    null
                                }
                            }
                        }
                    }
                    SyncGroup(tr("同步偏好", "同步偏好", "Preferences")) {
                        SyncRow(
                            tr("自动同步", "自動同步", "Automatic sync"),
                            tr("数据变化立刻同步", "資料變化立刻同步", "Syncs as soon as data changes"),
                            checked = config.autoSync,
                            enabled = !busy
                        ) {
                            config.autoSync = !config.autoSync
                            SyncScheduler.updatePeriodic(context)
                            revision++
                        }
                        ChannelChoiceRow(
                            name = tr("照片仅预览", "相片僅預覽", "Photo previews only"),
                            subtitle = tr("原图留在网盘", "原圖留在網盤", "Originals stay in the cloud"),
                            selected = config.previewOnlyPhotos,
                            enabled = !busy
                        ) {
                            config.previewOnlyPhotos = true
                            revision++
                        }
                        ChannelChoiceRow(
                            name = tr("自动下载原图", "自動下載原圖", "Download originals automatically"),
                            subtitle = null,
                            selected = !config.previewOnlyPhotos,
                            enabled = !busy
                        ) {
                            config.previewOnlyPhotos = false
                            revision++
                            // 切到自动下载后立即同步补齐原图。
                            if (config.enabled) {
                                SyncScheduler.enqueueManual(context)
                            }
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
                                    tr("保存", "儲存", "Save"),
                                    null,
                                    enabled = !busy
                                ) { saveEditedChannel() }
                            }
                        }
                    }
                    SyncGroup(tr("同步", "同步", "Sync")) {
                        SyncRow(
                            tr("停止同步", "停止同步", "Stop sync"),
                            tr("暂停自动同步，日记保留", "暫停自動同步，日記保留", "Pauses automatic sync; diaries stay"),
                            enabled = !busy
                        ) { stopConfirm = true }
                        SyncRow(
                            tr("断开同步", "斷開同步", "Disconnect"),
                            tr("退出网盘账号同步，不删日记；重新登录同一账号可恢复", "退出網盤帳號同步，不刪日記；重新登入同一帳號可恢復", "Stops syncing with this cloud account; diaries stay. Sign in again to resume"),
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

    if (mergeConfirm) {
        PaperDialog(
            onDismissRequest = {
                mergeConfirm = false
                pendingSetup = null
                pendingTree = null
            },
            title = { Text(tr("如何开始同步？", "合併本機已有日記？", "Merge existing diaries?")) },
            text = {
                Text(
                    tr(
                        "合并会读取网盘日记。旧数据残缺时会另建空间。空白加入只上传本机日记，两种方式都保留旧文件。",
                        "合併會讀取網盤日記。舊資料殘缺時會另建空間。空白加入只上傳本機日記，兩種方式都保留舊檔案。",
                        "Merge reads your cloud entries and starts a new space if they’re incomplete. Starting fresh uploads only this phone’s entries. Both keep existing files."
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
                }) { Text(tr("空白加入", "空白加入", "Start fresh")) }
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
                        "暂停同步并取消后台任务；日记保留，可重新开启。",
                        "暫停同步並取消背景工作；日記保留，可重新開啟。",
                        "Sync pauses and background work is cancelled; diaries stay."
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
                        "断开后这台手机不再同步，日记保留。重新登录同一网盘账号即可恢复同步。",
                        "斷開後這台手機不再同步，日記保留。重新登入同一網盤帳號即可恢復同步。",
                        "This phone stops syncing; diaries stay. Sign in with the same cloud account to resume."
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
                            // 旧钥匙文件保留：旧版数据未迁移前删掉会
                            // 失去唯一可读材料；明文同步不再使用它。
                            SyncCredentialStore(context).deleteAll(spaceId)
                        }
                        // 暂存令牌一并清除，不留无主凭据。
                        OneDriveAuthStaging.clearStagedTokens(context)
                        if (currentChannel == SyncChannel.LOCAL) {
                            SafSyncAdapter.releasePersistable(
                                context, config.treeUri
                            )
                        }
                        SyncRunner.exclusive {
                            config.activeTargetId?.let { store.saveSyncTargetSnapshot(it) }
                            val next = config.targets().firstOrNull { it.id != config.activeTargetId }
                            if (next != null) store.activateSyncTarget(next.id, next.spaceId)
                            config.clearSpace()
                            if (next != null) {
                                config.applyTarget(next)
                                config.enabled = config.targets().any { it.enabled }
                                SyncScheduler.updatePeriodic(context)
                            }
                        }
                        withContext(Dispatchers.Main) {
                            devices = emptyList()
                            serverDevices = emptyList()
                            devicesLoaded = false
                            formState = ChannelFormState(SyncChannelParams.fromConfig(config))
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
        val progress by SyncProgressBus.state.collectAsState()
        PaperDialog(
            onDismissRequest = {},
            confirmButton = null,
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val current = progress
                    if (current != null && current.total > 0) {
                        LinearProgressIndicator(
                            progress = {
                                (current.done.toFloat() / current.total).coerceIn(0f, 1f)
                            },
                            modifier = Modifier.fillMaxWidth()
                        )
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    Text(
                        when (current?.stage) {
                            io.daytrace.app.sync.SyncProgressStage.UPLOADING ->
                                tr("正在上传 ${current.done}/${current.total}",
                                    "正在上傳 ${current.done}/${current.total}",
                                    "Uploading ${current.done}/${current.total}")
                            io.daytrace.app.sync.SyncProgressStage.DOWNLOADING ->
                                tr("正在下载 ${current.done}/${current.total}",
                                    "正在下載 ${current.done}/${current.total}",
                                    "Downloading ${current.done}/${current.total}")
                            io.daytrace.app.sync.SyncProgressStage.CONVERTING ->
                                tr("正在整理旧同步数据 ${current.done}/${current.total}",
                                    "正在整理舊同步資料 ${current.done}/${current.total}",
                                    "Preparing existing sync data ${current.done}/${current.total}")
                            io.daytrace.app.sync.SyncProgressStage.FINISHING ->
                                tr("即将完成…", "即將完成…", "Finishing…")
                            else -> tr("处理中…", "處理中…", "Working…")
                        }
                    )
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
    "accessKeyId" -> tr("Access Key ID", "Access Key ID", "Access Key ID")
    "secret" -> tr("Secret Access Key", "Secret Access Key", "Secret Access Key")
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
        "坚果云、Nextcloud、NAS",
        "堅果雲、Nextcloud、NAS",
        "Jianguoyun, Nextcloud, NAS"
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
    // 开关行整行可点（Role.Switch），与设置页同一 PaperSwitch；
    // 状态文案（已开启/已暂停）与开关图形双重表达，不只靠颜色。
    val toggle = if (checked == null) Modifier
        else Modifier.toggleable(checked, enabled = enabled, role = Role.Switch) { action() }
    Row(
        Modifier.fillMaxWidth().then(toggle).heightIn(min = 53.dp)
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
            PaperSwitch(checked, enabled)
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
        is io.daytrace.app.sync.ProfilePayload ->
            "个人资料" + if (payload.nickname.isNotEmpty())
                " · ${payload.nickname}" else ""
    }
