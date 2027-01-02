package io.daytrace.app.sync

import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/**
 * OneDrive 同步适配器（Microsoft Graph 应用专属目录 AppFolder）。
 * 纯 Kotlin + OkHttp（经 [OneDriveTransport] 注入以便单测），无新依赖，
 * 兼容 API 26；不引入 MSAL，OAuth 2.0 授权码 + PKCE 按官方协议
 * 直接实现（见 [OneDriveOAuth]）。
 *
 * 权限最小化：只申请 `Files.ReadWrite.AppFolder` + `offline_access`，
 * 访问被限制在应用专属目录 `/me/drive/special/approot`（用户 OneDrive
 * 中 `Apps/<应用名>`），同步对象放在其下可配置子目录（默认
 * `daytrace/v1`）。不申请 User.Read/openid，因此界面不显示账号名，
 * 只显示登录状态。令牌由调用方存 Android Keystore 包装文件
 * （见 SyncCredentialStore / OneDriveAuthStaging），本文件不落盘、
 * 不打日志；异常只含操作名、HTTP 状态与 Graph 错误码，不含令牌、
 * 授权码、uploadUrl（预授权 URL 等同临时凭据）与正文。
 *
 * 验证程度（如实标注）：仅通过本地假 Graph 传输层单元测试验证协议
 * 逻辑；真实 Microsoft 账号**尚未真实验证**。Graph 文档未承诺
 * `conflictBehavior=fail` / If-Match 的原子条件写语义（官方问答亦
 * 明确未作原子 create-if-absent 保证），因此能力声明保守：
 * 初始全部为 false，[probeCapabilities] 用随机探针对象实测
 * 条件创建、If-Match 条件更新、上传会话交错写入、Range 与写后
 * 列举可见性后才更新声明；实测不通过则保持暂停写入，不静默降级。
 * 上传会话交错测试不通过时，单对象上限如实收紧到简单上传上限
 * （4 MiB），大附件拒绝写入而不是冒险覆盖。
 *
 * 对象映射：逻辑键原样映射为 approot 子目录下的相对路径
 * （changes/<id>、blobs/<id>、index/head.sync 等），父目录按需创建。
 * etag 翻译层与 S3/WebDAV 一致：[get] 返回内容 SHA-256；
 * [head]/[list] 返回 Graph 不透明 eTag（去引号）；[putConditional]
 * 接受内容 SHA 或 Graph eTag 两种 expectedEtag，内部换算为
 * If-Match，必要时下载校验当前内容 SHA。
 *
 * 上传：≤4 MiB 简单上传（PUT ...:/content，创建带
 * `@microsoft.graph.conflictBehavior=fail`，更新带 If-Match）；
 * 更大对象走 createUploadSession 分片（5 MiB/片，为 320 KiB 整数倍），
 * 会话创建带 conflictBehavior / If-Match，分片 PUT 到预授权
 * uploadUrl 时**不带** Authorization 头。下载经 302 跳转到预授权
 * URL，同样不带 Authorization；跳转与分页 nextLink 只接受 https，
 * nextLink 另外限定 graph.microsoft.com，防令牌外泄。
 * 删除走 Graph DELETE（进 OneDrive 回收站，保留期由微软决定）。
 */

/** OneDrive 适配器配置（非秘密参数；令牌不在此类型中）。 */
data class OneDriveConfig(
    /** approot 下子目录前缀，隔离本应用同步数据。 */
    val prefix: String = "daytrace/v1",
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 60_000,
    val maxAttempts: Int = 4,
    val baseRetryDelayMs: Long = 500,
    val maxRetryDelayMs: Long = 30_000
) {
    init {
        normalizeSyncPrefix(prefix)
    }
}

/**
 * OAuth 令牌组。access token 短期有效，refresh token 用于离线刷新
 * （offline_access）；[expiresAtEpochMilli] 为 access token 过期时刻。
 * toString 脱敏，令牌值绝不完整出现。
 */
class OneDriveTokens(
    val accessToken: String,
    val refreshToken: String,
    val expiresAtEpochMilli: Long
) {
    init {
        require(accessToken.isNotBlank()) { "access token 不得为空" }
        require(refreshToken.isNotBlank()) { "refresh token 不得为空" }
    }

    override fun toString(): String =
        "OneDriveTokens(access=${maskCredential(accessToken)}," +
            " refresh=${maskCredential(refreshToken)}," +
            " expiresAt=$expiresAtEpochMilli)"
}

/**
 * HTTP 传输注入点：生产实现走 [httpSyncRequest]（OkHttp，不跟随
 * 重定向，重定向由适配器显式处理并校验目标）；单元测试注入假
 * Graph 传输层，不触真实网络。重试/退避由调用方经
 * [httpSyncWithRetry] 统一承担，传输层只做单次请求。
 */
internal fun interface OneDriveTransport {
    fun execute(
        policy: HttpSyncPolicy,
        method: String,
        url: URL,
        headers: Map<String, String>,
        body: ByteArray?
    ): HttpSyncResult
}

internal val defaultOneDriveTransport = OneDriveTransport { policy, method, url, headers, body ->
    httpSyncRequest(policy, method, url, headers, body)
}

/**
 * Microsoft 身份平台 OAuth 2.0 授权码流程（公开客户端 + PKCE S256，
 * 无 client secret）。应用注册信息由曹朔确认：client id 与
 * `msauth://io.daytrace.app/callback` 重定向（Android 清单中
 * OneDriveAuthActivity 接收）。租户用 `common`（个人与工作/学校
 * 账号均可登录；AppFolder 委托权限的账号类型限制以微软实际
 * 授权结果为准，授权被拒时界面如实报错，不扩大权限范围重试）。
 */
object OneDriveOAuth {
    const val CLIENT_ID = "8f146156-721d-464c-94b4-7d7bec1c2281"
    const val REDIRECT_URI = "msauth://io.daytrace.app/callback"
    const val SCOPE = "Files.ReadWrite.AppFolder offline_access"
    const val AUTHORIZE_URL =
        "https://login.microsoftonline.com/common/oauth2/v2.0/authorize"
    const val TOKEN_URL =
        "https://login.microsoftonline.com/common/oauth2/v2.0/token"

    /** 待完成授权：state 防 CSRF，codeVerifier 为 PKCE 秘密。 */
    class PendingAuth(
        val state: String,
        val codeVerifier: String,
        val createdAtEpochMilli: Long
    ) {
        override fun toString(): String =
            "PendingAuth(state=${maskCredential(state)}," +
                " verifier=${maskCredential(codeVerifier)})"
    }

    private val secureRandom = SecureRandom()

    private fun randomBase64Url(bytes: Int): String {
        val raw = ByteArray(bytes)
        secureRandom.nextBytes(raw)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
    }

    /** PKCE S256 challenge：base64url(SHA-256(verifier))，无填充。 */
    fun codeChallenge(codeVerifier: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(codeVerifier.toByteArray(StandardCharsets.US_ASCII))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    /**
     * 生成待完成授权与浏览器授权 URL。prompt=select_account 让用户
     * 每次显式选账号，避免浏览器 SSO 静默登入错误账号后把同步
     * 数据写进他人 AppFolder。
     */
    fun begin(nowEpochMilli: Long = System.currentTimeMillis()): Pair<PendingAuth, String> {
        val pending = PendingAuth(
            state = randomBase64Url(32),
            codeVerifier = randomBase64Url(48),
            createdAtEpochMilli = nowEpochMilli
        )
        val params = linkedMapOf(
            "client_id" to CLIENT_ID,
            "response_type" to "code",
            "redirect_uri" to REDIRECT_URI,
            "response_mode" to "query",
            "scope" to SCOPE,
            "state" to pending.state,
            "code_challenge" to codeChallenge(pending.codeVerifier),
            "code_challenge_method" to "S256",
            "prompt" to "select_account"
        )
        val url = AUTHORIZE_URL + "?" + params.entries.joinToString("&") { (k, v) ->
            percentEncode(k) + "=" + percentEncode(v)
        }
        return pending to url
    }

    /** 用授权码 + PKCE verifier 换令牌。同步阻塞，调用方放后台线程。 */
    internal fun exchangeCode(
        code: String,
        codeVerifier: String,
        transport: OneDriveTransport = defaultOneDriveTransport,
        policy: HttpSyncPolicy = HttpSyncPolicy(),
        sleeper: (Long) -> Unit = { Thread.sleep(it) },
        nowEpochMilli: Long = System.currentTimeMillis()
    ): OneDriveTokens = tokenRequest(
        form = linkedMapOf(
            "client_id" to CLIENT_ID,
            "grant_type" to "authorization_code",
            "code" to code,
            "redirect_uri" to REDIRECT_URI,
            "code_verifier" to codeVerifier,
            "scope" to SCOPE
        ),
        previousRefreshToken = null,
        transport = transport,
        policy = policy,
        sleeper = sleeper,
        nowEpochMilli = nowEpochMilli
    )

    /** 用 refresh token 换新 access token；响应带新 refresh 时轮换。 */
    internal fun refresh(
        refreshToken: String,
        transport: OneDriveTransport = defaultOneDriveTransport,
        policy: HttpSyncPolicy = HttpSyncPolicy(),
        sleeper: (Long) -> Unit = { Thread.sleep(it) },
        nowEpochMilli: Long = System.currentTimeMillis()
    ): OneDriveTokens = tokenRequest(
        form = linkedMapOf(
            "client_id" to CLIENT_ID,
            "grant_type" to "refresh_token",
            "refresh_token" to refreshToken,
            "scope" to SCOPE
        ),
        previousRefreshToken = refreshToken,
        transport = transport,
        policy = policy,
        sleeper = sleeper,
        nowEpochMilli = nowEpochMilli
    )

    private fun tokenRequest(
        form: Map<String, String>,
        previousRefreshToken: String?,
        transport: OneDriveTransport,
        policy: HttpSyncPolicy,
        sleeper: (Long) -> Unit,
        nowEpochMilli: Long
    ): OneDriveTokens {
        val body = form.entries.joinToString("&") { (k, v) ->
            percentEncode(k) + "=" + percentEncode(v)
        }.toByteArray(StandardCharsets.UTF_8)
        val result = httpSyncWithRetry(policy, "OneDrive token", sleeper) {
            transport.execute(
                policy, "POST", URL(TOKEN_URL),
                mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                body
            )
        }
        if (result.status !in 200..299) {
            val errorCode = runCatching {
                MiniJson.parseObject(
                    String(result.body, StandardCharsets.UTF_8), "OneDrive token 响应"
                )["error"] as? String
            }.getOrNull()?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,64}")) }
            throw when {
                errorCode == "invalid_grant" -> SyncException.Permanent(
                    "OneDrive 登录已过期或被撤销，请重新登录 (invalid_grant)"
                )
                result.status == 429 || result.status in 500..599 ->
                    SyncException.Transient(
                        "OneDrive token: 服务端瞬时失败 (HTTP ${result.status})，已退避重试"
                    )
                else -> SyncException.Permanent(
                    "OneDrive token: 请求被拒绝 (HTTP ${result.status}" +
                        (errorCode?.let { " code=$it" } ?: "") + ")"
                )
            }
        }
        val root = MiniJson.parseObject(
            String(result.body, StandardCharsets.UTF_8), "OneDrive token 响应"
        )
        val access = (root["access_token"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw SyncException.Integrity("OneDrive token 响应缺少 access_token")
        val refresh = (root["refresh_token"] as? String)?.takeIf { it.isNotBlank() }
            ?: previousRefreshToken
            ?: throw SyncException.Integrity(
                "OneDrive token 响应缺少 refresh_token（offline_access 未授予？）"
            )
        val expiresInSec = (root["expires_in"] as? Number)?.toLong()
            ?.takeIf { it > 0 } ?: 3600L
        return OneDriveTokens(
            accessToken = access,
            refreshToken = refresh,
            expiresAtEpochMilli = nowEpochMilli + expiresInSec * 1000
        )
    }
}

/**
 * 令牌提供者：缓存 access token，临近过期（60 秒内）或被 Graph
 * 拒绝（401 时调用方强制刷新）时用 refresh token 刷新，并经
 * [onRefreshed] 把轮换后的令牌组交调用方持久化（Keystore 包装
 * 存储）。持久化失败抛 Permanent 暂停同步，避免只在内存里持有
 * 新 refresh token、进程重启后旧令牌已被服务端作废而被迫重登
 * 却无人知晓。线程安全，同步阻塞。
 */
class OneDriveTokenProvider internal constructor(
    initial: OneDriveTokens,
    private val transport: OneDriveTransport = defaultOneDriveTransport,
    private val policy: HttpSyncPolicy = HttpSyncPolicy(),
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val onRefreshed: (OneDriveTokens) -> Unit = {}
) {
    @Volatile
    private var tokens: OneDriveTokens = initial

    fun current(): OneDriveTokens = tokens

    @Synchronized
    fun accessToken(forceRefresh: Boolean = false): String {
        val now = clock()
        if (!forceRefresh && tokens.expiresAtEpochMilli - now > 60_000) {
            return tokens.accessToken
        }
        val refreshed = OneDriveOAuth.refresh(
            refreshToken = tokens.refreshToken,
            transport = transport,
            policy = policy,
            sleeper = sleeper,
            nowEpochMilli = now
        )
        try {
            onRefreshed(refreshed)
        } catch (e: Exception) {
            throw SyncException.Permanent(
                "OneDrive 令牌刷新后保存失败，已暂停同步，请重新登录", e
            )
        }
        tokens = refreshed
        return refreshed.accessToken
    }

    override fun toString(): String = "OneDriveTokenProvider(tokens=$tokens)"
}

/**
 * OneDrive 适配器。所有方法同步阻塞，调用方放后台线程。
 * [transport]/[sleeper] 可注入以便测试不触真实网络、不真实等待。
 */
class OneDriveSyncAdapter internal constructor(
    private val config: OneDriveConfig,
    private val tokenProvider: OneDriveTokenProvider,
    private val transport: OneDriveTransport = defaultOneDriveTransport,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) : SyncAdapter {

    constructor(
        config: OneDriveConfig,
        tokenProvider: OneDriveTokenProvider
    ) : this(config, tokenProvider, defaultOneDriveTransport, { Thread.sleep(it) })

    private val prefix: String = normalizeSyncPrefix(config.prefix)
    private val policy = HttpSyncPolicy(
        connectTimeoutMs = config.connectTimeoutMs,
        readTimeoutMs = config.readTimeoutMs,
        maxAttempts = config.maxAttempts,
        baseRetryDelayMs = config.baseRetryDelayMs,
        maxRetryDelayMs = config.maxRetryDelayMs
    )

    /** 已确认存在的远端目录 → item id（含配置前缀），避免逐次建目录。 */
    private val ensuredDirs = mutableMapOf<String, String>()
    @Volatile private var approotId: String? = null

    /**
     * 当前能力声明。初始保守（全部 false），[probeCapabilities]
     * 实测后更新；未通过探测前写操作被 [checkWriter] 拒绝，
     * 读操作（get/head/list）不受影响，便于先核对远端内容。
     */
    @Volatile
    override var capabilities: Capabilities = Capabilities(
        conditionalWrite = false,
        consistentList = false,
        atomicWrite = false,
        rangeRead = false,
        maxObjectBytes = maxBufferedObjectBytes
    )
        private set

    @Volatile private var blocked = true
    private fun checkWriter() {
        if (blocked) throw SyncException.Capability(
            "OneDrive 未通过写入探测，已暂停写入；请先连接测试"
        )
    }

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        checkWriter()
        validateSyncKey(key)
        checkSize(bytes)
        return createObjectRaw(key, bytes) != STATUS_CONFLICT
    }

    override fun get(key: String): StoredObject? {
        validateSyncKey(key)
        val body = download(key, range = null) ?: return null
        return StoredObject(key, body, sha256Hex(body))
    }

    /**
     * Range 分段下载（断点续传用）。对象不存在返回 null；offset 超出
     * 末尾返回空数组；服务端忽略 Range 返回整对象时本地切片并如实
     * 把 rangeRead 降为 false。
     */
    fun getRange(key: String, offset: Long, length: Long): ByteArray? {
        validateSyncKey(key)
        require(offset >= 0) { "offset 不得为负" }
        require(length > 0) { "length 必须为正数" }
        return download(key, range = offset to length)
    }

    override fun head(key: String): ObjectMeta? {
        validateSyncKey(key)
        val entry = metadata(key) ?: return null
        if (entry.isFolder) return null
        return ObjectMeta(key, entry.sizeBytes, entry.eTag, entry.lastModifiedEpochMilli)
    }

    override fun list(prefix: String): List<ObjectMeta> {
        val baseDir = when {
            prefix.isEmpty() -> ""
            prefix.endsWith("/") -> prefix.trimEnd('/')
            '/' in prefix -> prefix.substringBeforeLast('/')
            else -> ""
        }
        val result = mutableListOf<ObjectMeta>()
        val pending = ArrayDeque<String>()
        val visited = mutableSetOf<String>()
        pending.add(baseDir)
        while (pending.isNotEmpty()) {
            val dir = pending.removeFirst()
            if (!visited.add(dir)) continue
            for (entry in children(dir)) {
                if (entry.isFolder) {
                    pending.add(entry.key)
                } else if (entry.key.startsWith(prefix)) {
                    result += ObjectMeta(
                        entry.key, entry.sizeBytes, entry.eTag,
                        entry.lastModifiedEpochMilli
                    )
                }
            }
        }
        return result.sortedBy { it.key }
    }

    // listPage 用接口默认实现（基于 list 切片）：Graph children 分页
    // 游标是 nextLink URL，与接口的键游标语义不一致，不冒充原生分页。

    override fun delete(key: String): Boolean {
        checkWriter()
        validateSyncKey(key)
        return deleteRaw(key)
    }

    /** 按 item id 删除；不存在返回 false。探针清理也走此路。 */
    private fun deleteRaw(key: String): Boolean {
        val entry = metadata(key) ?: return false
        val id = entry.id
            ?: throw SyncException.Integrity("OneDrive 对象缺少 id，已暂停同步")
        val result = executeGraph(
            "OneDrive DELETE", "DELETE",
            URL("$GRAPH_ITEMS/${percentEncode(id)}")
        )
        if (result.status == 404) return false
        ensureSuccess("OneDrive DELETE", result)
        return true
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? {
        checkWriter()
        validateSyncKey(key)
        checkSize(bytes)
        val newSha = sha256Hex(bytes)
        val current = metadata(key)?.takeIf { !it.isFolder }
        if (current == null) {
            if (expectedEtag != null) return null
            val status = createObjectRaw(key, bytes)
            return if (status == STATUS_CONFLICT) {
                if (get(key)?.etag == newSha) newSha else null
            } else {
                newSha
            }
        }
        val serverEtag = current.eTag
            ?: throw SyncException.Capability("OneDrive 条件更新缺少 eTag")
        val currentSha = get(key)?.etag
        val matchesExpected = expectedEtag != null &&
            (expectedEtag == currentSha || expectedEtag == serverEtag)
        if (!matchesExpected) {
            // 已是目标内容（响应丢失后重试/并发写了相同内容）：幂等成功。
            return if (currentSha == newSha) newSha else null
        }
        val status = updateObjectRaw(key, bytes, serverEtag)
        return if (status == STATUS_CONFLICT) {
            if (get(key)?.etag == newSha) newSha else null
        } else {
            newSha
        }
    }

    /**
     * 实测渠道能力：approot 可达（令牌与 AppFolder 权限有效）后，
     * 用随机探针对象验证简单上传条件创建（conflictBehavior=fail
     * 第二次必须被拒且不覆盖）、If-Match 条件更新（有效 eTag 成功、
     * 过期 eTag 被拒且不覆盖）、上传会话交错写入（会话创建后他人
     * 先写，会话提交必须被拒且不覆盖，创建与更新各一次）、Range
     * 与写后列举可见。探针对象最后清理。
     *
     * 结论口径与 S3 一致：conditionalWrite = 条件创建 && 条件更新；
     * atomicWrite 同口径（简单上传单请求判定+写入、会话提交才可见）。
     * 会话交错任一不通过时 maxObjectBytes 收紧到简单上传上限，
     * 大对象拒绝写入。凭据/权限错误抛 [SyncException.Permanent]、
     * 网络不通抛 [SyncException.Transient]，且撤销写入能力；
     * 只有服务端明确的协议行为才把对应能力记为 false。
     */
    @Synchronized
    fun probeCapabilities(): Capabilities {
        blocked = true
        capabilities = Capabilities(
            false, false, false, maxObjectBytes = maxBufferedObjectBytes
        )
        // approot 首次请求即创建应用专属目录；同时验证令牌与权限。
        val root = executeGraph(
            "OneDrive approot", "GET",
            URL("$GRAPH_APPROOT?\$select=id,name,folder,specialFolder")
        )
        ensureSuccess("OneDrive approot", root)

        val probeKey = "daytrace-probe/" + UUID.randomUUID().toString()
        val sessionKey = "daytrace-probe/" + UUID.randomUUID().toString()
        var conditionalCreate = false
        var conditionalUpdate = false
        var sessionCreateOk = false
        var sessionUpdateOk = false
        var rangeOk = false
        var listVisible = false
        var primary: Throwable? = null
        try {
            val first = "daytrace-probe-v1".toByteArray(StandardCharsets.UTF_8)
            if (createObjectRaw(probeKey, first) == STATUS_CONFLICT) {
                throw SyncException.Transient("OneDrive 探针键冲突，请重试探测")
            }
            val second = createObjectRaw(
                probeKey, "daytrace-probe-overwrite".toByteArray(StandardCharsets.UTF_8)
            )
            conditionalCreate = second == STATUS_CONFLICT &&
                get(probeKey)?.bytes?.contentEquals(first) == true

            val eTag1 = metadata(probeKey)?.eTag
            if (conditionalCreate && eTag1 != null) {
                val next = "daytrace-probe-v2".toByteArray(StandardCharsets.UTF_8)
                val changed = updateObjectRaw(probeKey, next, eTag1)
                val stale = updateObjectRaw(probeKey, first, eTag1)
                conditionalUpdate = changed != STATUS_CONFLICT &&
                    stale == STATUS_CONFLICT &&
                    get(probeKey)?.bytes?.contentEquals(next) == true
            }

            // 上传会话交错创建：先建会话，再由简单上传抢先创建，
            // 会话提交不得覆盖抢先写入的内容。
            val other = "daytrace-probe-other".toByteArray(StandardCharsets.UTF_8)
            sessionCreateOk = withHeal("OneDrive PUT(chunk)") {
                val createHandle = createUploadSession(
                    sessionKey, "fail", null, ensureParentDirs(sessionKey), null
                )
                if (createHandle == null) {
                    // 自愈重试时抢先写入已存在、会话创建被拒，同样证明条件写。
                    get(sessionKey)?.bytes?.contentEquals(other) == true
                } else {
                    createObjectRaw(sessionKey, other)
                    val status = uploadToSession(
                        createHandle,
                        "daytrace-probe-session".toByteArray(StandardCharsets.UTF_8)
                    )
                    status == STATUS_CONFLICT &&
                        get(sessionKey)?.bytes?.contentEquals(other) == true
                }
            }

            // 上传会话交错更新：以当前 eTag 建更新会话，再由简单
            // 上传推进版本，会话提交不得覆盖新版本。
            val eTag2 = metadata(probeKey)?.eTag
            if (conditionalUpdate && eTag2 != null) {
                val third = "daytrace-probe-v3".toByteArray(StandardCharsets.UTF_8)
                sessionUpdateOk = withHeal("OneDrive PUT(chunk)") {
                    val probeId = metadata(probeKey)?.id
                    val updateHandle = if (probeId == null) null else
                        createUploadSession(probeKey, "replace", eTag2, null, probeId)
                    if (updateHandle == null) {
                        get(probeKey)?.bytes?.contentEquals(third) == true
                    } else {
                        updateObjectRaw(probeKey, third, eTag2)
                        val status = uploadToSession(
                            updateHandle,
                            "daytrace-probe-session-v4".toByteArray(StandardCharsets.UTF_8)
                        )
                        status == STATUS_CONFLICT &&
                            get(probeKey)?.bytes?.contentEquals(third) == true
                    }
                }
            }

            rangeOk = getRange(probeKey, 0, 1)?.size == 1
            listVisible = list("daytrace-probe/").any { it.key == probeKey }
        } catch (e: Throwable) {
            primary = e
        } finally {
            for (key in listOf(probeKey, sessionKey)) {
                try {
                    deleteRaw(key)
                } catch (e: Throwable) {
                    if (primary == null) primary = e
                }
            }
        }
        primary?.let { throw it }
        val conditional = conditionalCreate && conditionalUpdate
        capabilities = Capabilities(
            conditionalWrite = conditional,
            consistentList = listVisible,
            atomicWrite = conditional,
            rangeRead = rangeOk,
            maxObjectBytes = if (sessionCreateOk && sessionUpdateOk) {
                maxBufferedObjectBytes
            } else {
                SIMPLE_UPLOAD_MAX_BYTES
            }
        )
        blocked = !capabilities.supportsMultiDeviceWrite()
        return capabilities
    }

    override fun toString(): String =
        "OneDriveSyncAdapter(prefix=$prefix, capabilities=$capabilities)"

    // ---- 内部实现 ----

    private class GraphEntry(
        val id: String?,
        val name: String,
        val key: String,
        val isFolder: Boolean,
        val sizeBytes: Long,
        val eTag: String?,
        val lastModifiedEpochMilli: Long?
    )

    private fun checkSize(bytes: ByteArray) {
        if (bytes.size.toLong() > capabilities.maxObjectBytes) {
            throw SyncException.Capability(
                "对象大小 ${bytes.size} 超过 OneDrive 当前单对象上限 " +
                    "${capabilities.maxObjectBytes}（上传会话条件写未实测通过时" +
                    "只允许简单上传），已拒绝写入"
            )
        }
    }

    /** 逻辑目录的完整相对路径；空目录即配置前缀本身，不带尾斜杠。 */
    private fun remoteDir(dir: String): String = when {
        dir.isEmpty() -> prefix
        prefix.isEmpty() -> dir
        else -> "$prefix/$dir"
    }

    /** 父目录/目标 item 不存在（404 itemNotFound）的自愈信号。 */
    private class ParentMissing : Exception()

    /**
     * 404 自愈：清目录 id 缓存、重建父目录链后重试一次。
     * 第二次仍 404 如实抛 Permanent，绝不假成功。真实账号
     * 2027-01-02 实测：upload session 分片 PUT 回 404
     * itemNotFound，会话已死，必须重建父目录并重建会话重传。
     */
    private fun <T> withHeal(op: String, block: () -> T): T {
        return try {
            block()
        } catch (e: ParentMissing) {
            synchronized(ensuredDirs) { ensuredDirs.clear() }
            approotId = null
            try {
                block()
            } catch (e2: ParentMissing) {
                throw SyncException.Permanent(
                    "$op: OneDrive 目标不存在 (HTTP 404 code=itemNotFound)，" +
                        "重建父目录重试后仍失败，已暂停同步"
                )
            }
        }
    }

    /**
     * 带 Authorization 的 Graph 请求：瞬时失败退避重试；401 时
     * 强制刷新令牌后重试一次（401 表示请求未被执行，重放安全），
     * 仍 401 交上层按永久失败处理（重新登录）。
     */
    private fun executeGraph(
        op: String,
        method: String,
        url: URL,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null
    ): HttpSyncResult {
        var refreshed = false
        while (true) {
            val result = httpSyncWithRetry(policy, op, sleeper) {
                transport.execute(
                    policy, method, url,
                    headers + ("Authorization" to "Bearer " + tokenProvider.accessToken()),
                    body
                )
            }
            if (result.status != 401 || refreshed) return result
            tokenProvider.accessToken(forceRefresh = true)
            refreshed = true
        }
    }

    /** 预授权 URL 请求（uploadUrl / 下载跳转）：绝不带 Authorization。 */
    private fun executePreauth(
        op: String,
        method: String,
        url: URL,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null
    ): HttpSyncResult {
        requireHttps(url, op)
        return httpSyncWithRetry(policy, op, sleeper) {
            transport.execute(policy, method, url, headers, body)
        }
    }

    private fun requireHttps(url: URL, op: String) {
        if (!url.protocol.equals("https", ignoreCase = true)) {
            throw SyncException.Integrity("$op: 服务端返回非 HTTPS 地址，已拒绝")
        }
    }

    /** 非 2xx（且非调用方已处理的 404/409/412）分类抛异常。 */
    private fun ensureSuccess(op: String, result: HttpSyncResult) {
        if (result.status in 200..299) return
        val code = graphErrorCode(result.body)
        val detail = if (code == null) "" else " code=$code"
        throw when {
            result.status == 401 -> SyncException.Permanent(
                "$op: OneDrive 登录已失效，请重新登录 (HTTP 401$detail)"
            )
            result.status == 403 -> SyncException.Permanent(
                "$op: OneDrive 权限不足 (HTTP 403$detail)，" +
                    "请确认账号类型与 AppFolder 授权"
            )
            result.status == 507 || code?.contains("quota", ignoreCase = true) == true ->
                SyncException.Permanent("$op: OneDrive 存储空间不足 (HTTP ${result.status}$detail)")
            result.status == 413 -> SyncException.Permanent(
                "$op: 对象超过 OneDrive 单文件上限 (HTTP 413$detail)"
            )
            else -> httpStatusException(op, result.status, code)
        }
    }

    /** 只提取 Graph 错误码（不回显 message 与响应体原文）。 */
    private fun graphErrorCode(body: ByteArray): String? {
        if (body.isEmpty() || body.size > 1024 * 1024) return null
        val root = runCatching {
            MiniJson.parseObject(String(body, StandardCharsets.UTF_8), "OneDrive 错误响应")
        }.getOrNull() ?: return null
        val error = root["error"] as? Map<*, *> ?: return null
        return (error["code"] as? String)
            ?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]{1,64}")) }
    }

    private fun parseEntry(key: String, obj: Map<*, *>): GraphEntry = GraphEntry(
        id = obj["id"] as? String,
        name = obj["name"] as? String ?: key.substringAfterLast('/'),
        key = key,
        isFolder = obj["folder"] != null,
        sizeBytes = (obj["size"] as? Number)?.toLong() ?: 0L,
        eTag = normalizeEtag(obj["eTag"] as? String),
        lastModifiedEpochMilli = parseGraphTime(obj["lastModifiedDateTime"] as? String)
    )

    /** Graph 时间为 ISO-8601（可能带 7 位小数秒）；仅诊断用途。 */
    private fun parseGraphTime(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        parseIso8601(raw)?.let { return it }
        val trimmed = raw.trim().replace(Regex("\\.\\d+Z$"), "Z")
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return try {
            format.parse(trimmed)?.time
        } catch (_: Exception) {
            null
        }
    }

    /** 单对象元信息；不存在返回 null。按 item id 逐级解析，不走 approot 子路径。 */
    private fun metadata(key: String): GraphEntry? {
        val dir = key.substringBeforeLast('/', "")
        val parentId = walkRemoteDir(remoteDir(dir)) ?: return null
        return findChild(parentId, key.substringAfterLast('/'), key)
            ?.takeIf { !it.isFolder }
    }

    /** approot 相对目录逐级解析为 item id；任一级不存在返回 null。 */
    private fun walkRemoteDir(remoteDir: String): String? {
        var parentId = approotItemId()
        if (remoteDir.isEmpty()) return parentId
        var current = ""
        for (segment in remoteDir.split("/")) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            val entry = findChild(parentId, segment, current) ?: return null
            if (!entry.isFolder) return null
            parentId = entry.id ?: throw SyncException.Integrity(
                "OneDrive 目录缺少 id，已暂停同步"
            )
            synchronized(ensuredDirs) { ensuredDirs[current] = parentId }
        }
        return parentId
    }

    private fun findChild(parentId: String, name: String, key: String): GraphEntry? =
        childrenById(parentId, key.substringBeforeLast('/', ""))
            ?.firstOrNull { it.name == name }

    /**
     * 按父目录 item id 列举子条目（分页跟随 nextLink）；
     * 目录不存在返回 null。条目 key 以 [dirKey] 为前缀拼逻辑键。
     */
    private fun childrenById(parentId: String, dirKey: String): List<GraphEntry>? {
        val result = mutableListOf<GraphEntry>()
        var url: URL? = URL(
            "$GRAPH_ITEMS/${percentEncode(parentId)}/children" +
                "?\$top=200&\$select=id,name,size,eTag,lastModifiedDateTime,folder,file"
        )
        var pages = 0
        while (url != null) {
            if (++pages > MAX_LIST_PAGES) {
                throw SyncException.Integrity("OneDrive 列举分页过多，已中止")
            }
            val page = executeGraph("OneDrive LIST", "GET", url)
            if (page.status == 404) return null
            ensureSuccess("OneDrive LIST", page)
            val root = MiniJson.parseObject(
                String(page.body, StandardCharsets.UTF_8), "OneDrive 列举响应"
            )
            val values = root["value"] as? List<*>
                ?: throw SyncException.Integrity("OneDrive 列举响应缺少 value")
            for (value in values) {
                val obj = value as? Map<*, *> ?: continue
                val name = obj["name"] as? String ?: continue
                if (name.isBlank() || '/' in name || name == "." || name == "..") continue
                val key = if (dirKey.isEmpty()) name else "$dirKey/$name"
                result += parseEntry(key, obj)
            }
            val next = root["@odata.nextLink"] as? String
            url = next?.let {
                val parsed = try {
                    URL(it)
                } catch (e: Exception) {
                    throw SyncException.Integrity("OneDrive 列举 nextLink 非法", e)
                }
                requireHttps(parsed, "OneDrive LIST")
                if (!parsed.host.equals("graph.microsoft.com", ignoreCase = true)) {
                    throw SyncException.Integrity(
                        "OneDrive 列举 nextLink 主机异常，已拒绝（防令牌外泄）"
                    )
                }
                parsed
            }
        }
        return result
    }

    /** 目录子条目；目录不存在返回空表。 */
    private fun children(dir: String): List<GraphEntry> {
        val parentId = walkRemoteDir(remoteDir(dir)) ?: return emptyList()
        return childrenById(parentId, dir) ?: emptyList()
    }

    /**
     * 下载对象本体；不存在返回 null。[range] 非空时分段下载，
     * 语义同 [getRange]。Graph 先返回 302 跳转到预授权 URL，
     * 跳转请求不带 Authorization，Range 只加在跳转目标上。
     */
    private fun download(key: String, range: Pair<Long, Long>?): ByteArray? {
        val rangeHeaders = if (range == null) {
            emptyMap()
        } else {
            mapOf("Range" to "bytes=${range.first}-${range.first + range.second - 1}")
        }
        val entry = metadata(key) ?: return null
        val id = entry.id
            ?: throw SyncException.Integrity("OneDrive 对象缺少 id，已暂停同步")
        val first = executeGraph(
            "OneDrive GET(content)", "GET",
            URL("$GRAPH_ITEMS/${percentEncode(id)}/content"), rangeHeaders
        )
        if (first.status == 404) return null
        val result = if (first.status in REDIRECT_STATUSES) {
            val location = first.header("location")
                ?: throw SyncException.Integrity("OneDrive 下载跳转缺少 Location")
            val target = try {
                URL(location)
            } catch (e: Exception) {
                throw SyncException.Integrity("OneDrive 下载跳转地址非法", e)
            }
            executePreauth("OneDrive GET(download)", "GET", target, rangeHeaders)
        } else {
            first
        }
        if (result.status == 404) return null
        if (range != null && result.status == 416) return ByteArray(0)
        ensureSuccess("OneDrive GET(content)", result)
        if (range == null) return result.body
        if (result.status == 206) {
            if (!capabilities.rangeRead) {
                capabilities = capabilities.copy(rangeRead = true)
            }
            return result.body
        }
        // 200：服务端忽略 Range。切片返回正确内容，但如实降级能力声明。
        if (capabilities.rangeRead) {
            capabilities = capabilities.copy(rangeRead = false)
        }
        if (range.first >= result.body.size) return ByteArray(0)
        val from = range.first.toInt()
        val to = minOf(result.body.size.toLong(), range.first + range.second).toInt()
        return result.body.copyOfRange(from, to)
    }

    /**
     * 逐级创建父目录（含配置前缀）。conflictBehavior=fail 下
     * 409 表示已存在（并发创建或同名文件）：回读确认是目录才
     * 视为存在，同名文件明确报错，不静默当目录用。
     */
    private fun ensureParentDirs(key: String): String {
        val dir = key.substringBeforeLast('/', "")
        val remoteDir = remoteDir(dir)
        if (remoteDir.isEmpty()) return approotItemId()
        // 真实账号实测（2027-01-01/02）：POST special/approot/children
        // 建目录回 400 invalidRequest（带不带 conflictBehavior 都一样）。
        // Graph 个人版已不接受该路由建文件夹；须先解析 approot 的
        // item id，再 POST /me/drive/items/{parentId}/children 逐级建。
        var parentId = approotItemId()
        var current = ""
        for (segment in remoteDir.split("/")) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            val cached = synchronized(ensuredDirs) { ensuredDirs[current] }
            if (cached != null) {
                parentId = cached
                continue
            }
            // 已存在则直接取 id；同名文件占用明确报错。
            val existing = findChild(parentId, segment, current)
            if (existing != null) {
                if (!existing.isFolder) throw SyncException.Permanent(
                    "OneDrive 应用目录中存在同名文件占用目录位置，已暂停同步"
                )
                val id = existing.id ?: throw SyncException.Integrity(
                    "OneDrive 目录缺少 id，已暂停同步"
                )
                synchronized(ensuredDirs) { ensuredDirs[current] = id }
                parentId = id
                continue
            }
            fun mkdir(conflictFail: Boolean): HttpSyncResult {
                val body = (
                    "{\"name\":${jsonString(segment)},\"folder\":{}" +
                        if (conflictFail) {
                            ",\"@microsoft.graph.conflictBehavior\":\"fail\"}"
                        } else {
                            "}"
                        }
                    ).toByteArray(StandardCharsets.UTF_8)
                return executeGraph(
                    "OneDrive MKDIR", "POST",
                    URL("$GRAPH_ITEMS/${percentEncode(parentId)}/children"),
                    mapOf("Content-Type" to "application/json"), body
                )
            }
            var result = mkdir(conflictFail = true)
            if (result.status == 400) result = mkdir(conflictFail = false)
            when {
                result.status in 200..299 -> {
                    val root = MiniJson.parseObject(
                        String(result.body, StandardCharsets.UTF_8),
                        "OneDrive 建目录响应"
                    )
                    val id = root["id"] as? String
                        ?: findChild(parentId, segment, current)?.id
                        ?: throw SyncException.Integrity(
                            "OneDrive 建目录未返回 id，已暂停同步"
                        )
                    synchronized(ensuredDirs) { ensuredDirs[current] = id }
                    parentId = id
                }
                result.status == 409 -> {
                    val existing = findChild(parentId, segment, current)
                        ?: throw SyncException.Integrity(
                            "OneDrive 目录冲突但回读不到，已暂停同步"
                        )
                    if (!existing.isFolder) throw SyncException.Permanent(
                        "OneDrive 应用目录中存在同名文件占用目录位置，已暂停同步"
                    )
                    val id = existing.id ?: throw SyncException.Integrity(
                        "OneDrive 目录缺少 id，已暂停同步"
                    )
                    synchronized(ensuredDirs) { ensuredDirs[current] = id }
                    parentId = id
                }
                result.status == 404 -> throw ParentMissing()
                else -> ensureSuccess("OneDrive MKDIR", result)
            }
        }
        return parentId
    }

    private fun approotItemId(): String {
        approotId?.let { return it }
        val result = executeGraph(
            "OneDrive approot", "GET", URL("$GRAPH_APPROOT?\$select=id")
        )
        ensureSuccess("OneDrive approot", result)
        val root = MiniJson.parseObject(
            String(result.body, StandardCharsets.UTF_8), "OneDrive approot 响应"
        )
        val id = root["id"] as? String
            ?: throw SyncException.Integrity("OneDrive approot 缺少 id，已暂停同步")
        approotId = id
        return id
    }

    private fun jsonString(value: String): String {
        val sb = StringBuilder("\"")
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append(String.format("\\u%04x", c.code))
                } else {
                    sb.append(c)
                }
            }
        }
        return sb.append('"').toString()
    }

    /**
     * 条件创建：返回 HTTP 状态（2xx 成功，[STATUS_CONFLICT] 已存在
     * 且未覆盖），其他失败分类抛异常。小对象简单上传带
     * conflictBehavior=fail；大对象上传会话带 conflictBehavior=fail。
     */
    private fun createObjectRaw(key: String, bytes: ByteArray): Int =
        withHeal("OneDrive PUT(create)") {
            val parentId = ensureParentDirs(key)
            if (bytes.size.toLong() <= SIMPLE_UPLOAD_MAX_BYTES) {
                val fileName = key.substringAfterLast('/')
                val url = URL(
                    "$GRAPH_ITEMS/${percentEncode(parentId)}" +
                        ":/${percentEncode(fileName)}:/content" +
                        "?@microsoft.graph.conflictBehavior=fail"
                )
                val result = executeGraph(
                    "OneDrive PUT(create)", "PUT", url,
                    mapOf("Content-Type" to "application/octet-stream"), bytes
                )
                when {
                    result.status == 409 || result.status == 412 -> STATUS_CONFLICT
                    result.status == 404 -> throw ParentMissing()
                    else -> {
                        ensureSuccess("OneDrive PUT(create)", result)
                        result.status
                    }
                }
            } else {
                val handle = createUploadSession(key, "fail", null, parentId, null)
                    ?: return@withHeal STATUS_CONFLICT
                uploadToSession(handle, bytes)
            }
        }

    /**
     * 条件更新：仅当当前 eTag 等于 [serverEtag] 时覆盖。
     * 返回 HTTP 状态（2xx 成功，[STATUS_CONFLICT] 条件不满足且
     * 未覆盖）。小对象简单上传带 If-Match；大对象会话创建带
     * If-Match + conflictBehavior=replace。
     */
    private fun updateObjectRaw(key: String, bytes: ByteArray, serverEtag: String): Int =
        withHeal("OneDrive PUT(update)") {
            ensureParentDirs(key)
            val entry = metadata(key) ?: return@withHeal STATUS_CONFLICT
            val id = entry.id
                ?: throw SyncException.Integrity("OneDrive 对象缺少 id，已暂停同步")
            if (bytes.size.toLong() <= SIMPLE_UPLOAD_MAX_BYTES) {
                val result = executeGraph(
                    "OneDrive PUT(update)", "PUT",
                    URL("$GRAPH_ITEMS/${percentEncode(id)}/content"),
                    mapOf(
                        "Content-Type" to "application/octet-stream",
                        "If-Match" to quotedEtag(serverEtag)
                    ),
                    bytes
                )
                when {
                    result.status == 409 || result.status == 412 -> STATUS_CONFLICT
                    result.status == 404 -> throw ParentMissing()
                    else -> {
                        ensureSuccess("OneDrive PUT(update)", result)
                        result.status
                    }
                }
            } else {
                val handle = createUploadSession(key, "replace", serverEtag, null, id)
                    ?: return@withHeal STATUS_CONFLICT
                uploadToSession(handle, bytes)
            }
        }

    /** 上传会话句柄；uploadUrl 为预授权地址，按凭据对待不入异常。 */
    private class UploadSession(val uploadUrl: URL)

    /**
     * 创建上传会话；条件不满足（409/412）返回 null。
     * [conflictBehavior] 为 fail（创建）或 replace（更新，须同时
     * 给 [ifMatchEtag]）。
     */
    private fun createUploadSession(
        key: String,
        conflictBehavior: String,
        ifMatchEtag: String?,
        parentId: String?,
        existingId: String?
    ): UploadSession? {
        val fileName = key.substringAfterLast('/')
        val body = (
            "{\"item\":{\"@microsoft.graph.conflictBehavior\":\"$conflictBehavior\"," +
                "\"name\":${jsonString(fileName)}}}"
            ).toByteArray(StandardCharsets.UTF_8)
        val headers = mutableMapOf("Content-Type" to "application/json")
        if (ifMatchEtag != null) headers["If-Match"] = quotedEtag(ifMatchEtag)
        // 新建走父目录 item id + 文件名，更新走对象 item id；
        // approot 子路径建会话在个人账号下分片 PUT 回 404。
        val url = if (existingId != null) {
            URL("$GRAPH_ITEMS/${percentEncode(existingId)}/createUploadSession")
        } else {
            URL(
                "$GRAPH_ITEMS/${percentEncode(parentId!!)}" +
                    ":/${percentEncode(fileName)}:/createUploadSession"
            )
        }
        val result = executeGraph(
            "OneDrive createUploadSession", "POST", url, headers, body
        )
        if (result.status == 409 || result.status == 412) return null
        if (result.status == 404) throw ParentMissing()
        ensureSuccess("OneDrive createUploadSession", result)
        val root = MiniJson.parseObject(
            String(result.body, StandardCharsets.UTF_8), "OneDrive 上传会话响应"
        )
        val uploadUrl = (root["uploadUrl"] as? String)?.takeIf { it.isNotBlank() }
            ?: throw SyncException.Integrity("OneDrive 上传会话响应缺少 uploadUrl")
        val parsed = try {
            URL(uploadUrl)
        } catch (e: Exception) {
            throw SyncException.Integrity("OneDrive uploadUrl 非法", e)
        }
        requireHttps(parsed, "OneDrive createUploadSession")
        return UploadSession(parsed)
    }

    /**
     * 分片上传到会话：每片 5 MiB（320 KiB 整数倍），带 Content-Range；
     * 202 按 nextExpectedRanges 推进，416 时查询会话状态续传；
     * 最终片 200/201 完成。条件冲突（409/412）返回
     * [STATUS_CONFLICT] 并尽力取消会话；其他失败取消会话后抛出，
     * 不留下可被读到的半成品（会话未完成前文件不可见）。
     */
    private fun uploadToSession(session: UploadSession, bytes: ByteArray): Int {
        var offset = 0L
        var iterations = 0
        val maxIterations = (bytes.size / SESSION_CHUNK_BYTES + 16).toInt()
        try {
            while (offset < bytes.size) {
                if (++iterations > maxIterations) {
                    throw SyncException.Transient("OneDrive 上传会话推进异常，已中止")
                }
                val end = minOf(offset + SESSION_CHUNK_BYTES, bytes.size.toLong()) - 1
                val chunk = bytes.copyOfRange(offset.toInt(), (end + 1).toInt())
                val result = executePreauth(
                    "OneDrive PUT(chunk)", "PUT", session.uploadUrl,
                    mapOf(
                        "Content-Type" to "application/octet-stream",
                        "Content-Range" to "bytes $offset-$end/${bytes.size}"
                    ),
                    chunk
                )
                when {
                    result.status == 200 || result.status == 201 -> {
                        if (end != bytes.size - 1L) {
                            throw SyncException.Integrity(
                                "OneDrive 上传会话提前完成，内容可能不完整"
                            )
                        }
                        return result.status
                    }
                    result.status == 202 -> {
                        val next = nextExpectedOffset(result.body)
                        offset = when {
                            next == null -> end + 1
                            next > offset -> next
                            else -> throw SyncException.Transient(
                                "OneDrive 上传会话未推进，已中止"
                            )
                        }
                    }
                    result.status == 409 || result.status == 412 -> {
                        cancelSession(session)
                        return STATUS_CONFLICT
                    }
                    result.status == 404 -> throw ParentMissing()
                    result.status == 416 -> {
                        val status = executePreauth(
                            "OneDrive GET(session)", "GET", session.uploadUrl
                        )
                        if (status.status == 404) {
                            throw SyncException.Transient(
                                "OneDrive 上传会话已失效，请重试同步"
                            )
                        }
                        ensureSuccess("OneDrive GET(session)", status)
                        offset = nextExpectedOffset(status.body)
                            ?: throw SyncException.Transient(
                                "OneDrive 上传会话状态异常，已中止"
                            )
                    }
                    else -> ensureSuccess("OneDrive PUT(chunk)", result)
                }
            }
            // bytes 为空不会走会话（简单上传）；走到这里说明服务端
            // 始终 202 未确认完成，按瞬时失败处理由上层读回收敛。
            throw SyncException.Transient("OneDrive 上传会话未确认完成")
        } catch (e: Throwable) {
            if (e !is SyncException.Capability) cancelSession(session)
            throw e
        }
    }

    /** 解析 nextExpectedRanges 首个起始偏移；无此字段返回 null。 */
    private fun nextExpectedOffset(body: ByteArray): Long? {
        if (body.isEmpty()) return null
        val root = runCatching {
            MiniJson.parseObject(
                String(body, StandardCharsets.UTF_8), "OneDrive 上传会话状态"
            )
        }.getOrNull() ?: return null
        val ranges = root["nextExpectedRanges"] as? List<*> ?: return null
        return ranges.mapNotNull { range ->
            (range as? String)?.substringBefore('-')?.toLongOrNull()
        }.minOrNull()
    }

    /** 尽力取消上传会话；失败不影响主流程结论。 */
    private fun cancelSession(session: UploadSession) {
        runCatching {
            executePreauth("OneDrive DELETE(session)", "DELETE", session.uploadUrl)
        }
    }

    companion object {
        /** Graph 简单上传上限（官方文档 4 MB）；超过走上传会话。 */
        const val SIMPLE_UPLOAD_MAX_BYTES: Long = 4L * 1024 * 1024

        private const val GRAPH_APPROOT =
            "https://graph.microsoft.com/v1.0/me/drive/special/approot"
        private const val GRAPH_ITEMS =
            "https://graph.microsoft.com/v1.0/me/drive/items"
        private const val STATUS_CONFLICT = 412
        private const val SESSION_CHUNK_BYTES = 5 * 1024 * 1024
        private const val MAX_LIST_PAGES = 1000
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
    }
}
