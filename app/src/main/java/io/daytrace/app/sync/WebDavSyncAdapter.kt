package io.daytrace.app.sync

import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.UUID
import org.w3c.dom.Element

/**
 * WebDAV 同步适配器（Nextcloud / 坚果云 / Apache mod_dav 等）。
 * 纯 Kotlin + OkHttp，无新依赖，兼容 API 26。
 *
 * 验证程度（如实标注）：仅通过本地 Python mock（PROPFIND/PUT/GET/HEAD/
 * DELETE/MKCOL/MOVE/PROPPATCH/条件头子集）验证；Nextcloud / 坚果云等
 * 真实服务**尚未真实验证**，各家对 If-Match/If-None-Match、死属性
 * （dead properties）、Depth 的支持差异很大，上线前必须用真实账号跑
 * [probeCapabilities] 与契约测试。
 *
 * 认证：Basic + HTTPS（推荐应用密码，如 Nextcloud 应用密码、坚果云
 * 第三方应用密码）。明文 http 仅允许显式打开的 localhost 测试。
 * Digest 认证未实现：服务端只提供 Digest 时抛 [SyncException.Permanent]
 * 并说明，不静默降级为明文或弱认证。
 *
 * etag 翻译层：引擎约定 etag = 内容 SHA-256，WebDAV ETag 为服务端
 * 不透明值。写入后尽力用 PROPPATCH 把 SHA-256 存为死属性
 * `{urn:daytrace:sync}sha256`（不支持死属性的服务自动跳过）；
 * [head]/[list] 优先返回该 SHA，无死属性时 etag 为 null（不冒充）；
 * [get] 返回实算 SHA；[putConditional] 接受 SHA 或服务端 ETag 两种
 * expectedEtag，内部换算为 If-Match，必要时下载校验。
 *
 * 能力声明保守：条件写默认不声明。[probeCapabilities] 实测
 * If-None-Match 创建、If-Match 更新、MOVE Overwrite:F 创建三条路径；
 * 创建可用 If-None-Match 或 MOVE 任一实现，但更新必须有 If-Match
 * 才声明 conditionalWrite=true。atomicWrite 与 S3/OneDrive 同口径：
 * 条件创建+条件更新实测通过（判定与写入同一请求、过期版本被拒
 * 且不覆盖）才声明；服务端忽略条件头时如实不声明、拒绝写入，
 * 不做先查后写的假条件写。
 *
 * 凭据只出现在 Authorization 头中，不入日志与异常；配置 toString 脱敏。
 */
data class WebDavConfig(
    /** WebDAV 集合 URL，如 https://dav.example.com/remote.php/dav/files/user/DayTrace */
    val baseUrl: String,
    val username: String,
    /** 密码或应用密码（推荐应用密码，可单独吊销）。 */
    val password: String,
    /** baseUrl 下的子目录前缀，隔离本应用数据；空表示直接用 baseUrl。 */
    val prefix: String = "",
    /**
     * 仅本地测试：允许 http://localhost 明文端点（mock 服务）。
     * 对远程主机无效，生产配置不要打开。
     */
    val allowInsecureLocalhost: Boolean = false,
    val connectTimeoutMs: Int = 8_000,
    val readTimeoutMs: Int = 25_000,
    val maxAttempts: Int = 3,
    val baseRetryDelayMs: Long = 500,
    val maxRetryDelayMs: Long = 8_000
) {
    init {
        require(username.isNotBlank()) { "username 不得为空" }
        require(password.isNotEmpty()) { "password 不得为空" }
        normalizeSyncPrefix(prefix)
    }

    /** 脱敏 toString：密码绝不完整出现。 */
    override fun toString(): String =
        "WebDavConfig(baseUrl=$baseUrl, username=${maskCredential(username)}," +
            " password=${maskCredential(password)}, prefix=$prefix)"
}

/** 条件创建策略，由探测决定；没有先查后写降级。 */
private enum class DavCreateStrategy { IF_NONE_MATCH, MOVE_OVERWRITE }

/**
 * WebDAV 适配器。所有方法同步阻塞，调用方放后台线程。
 * [sleeper] 可注入以便测试退避不真实等待。
 */
class WebDavSyncAdapter(
    private val config: WebDavConfig,
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) : SyncAdapter {

    private val baseUrlParsed: URL =
        requireSecureEndpoint(config.baseUrl, config.allowInsecureLocalhost, "WebDAV baseUrl")
    private val basePath: String = baseUrlParsed.path.trimEnd('/')
    private val prefix: String = normalizeSyncPrefix(config.prefix)
    private val policy = HttpSyncPolicy(
        connectTimeoutMs = config.connectTimeoutMs,
        readTimeoutMs = config.readTimeoutMs,
        maxAttempts = config.maxAttempts,
        baseRetryDelayMs = config.baseRetryDelayMs,
        maxRetryDelayMs = config.maxRetryDelayMs
    )
    private val authorization: String = "Basic " + Base64.getEncoder().encodeToString(
        "${config.username}:${config.password}".toByteArray(StandardCharsets.UTF_8)
    )

    /** 已确认存在的远端目录（逻辑路径），避免每次写入逐级 MKCOL。 */
    private val ensuredDirs = mutableSetOf<String>()

    /** 死属性支持：null 未知（尝试一次），false 已确认不支持则不再尝试。 */
    @Volatile private var deadPropsSupported: Boolean? = null

    @Volatile private var createStrategy: DavCreateStrategy = DavCreateStrategy.IF_NONE_MATCH

    /**
     * 当前能力声明。初始保守，[probeCapabilities]
     * 实测后更新。不满足多写条件时引擎拒绝多设备写入、降级单写。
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

    @Volatile private var blocked = false
    private fun checkWriter() {
        if (blocked) throw SyncException.Capability("未通过写入探测，已暂停")
    }

    /** 探针结论供上层缓存：创建策略与死属性支持，恢复时一并还原。 */
    val probeState: Pair<String, Boolean?>
        get() = createStrategy.name to deadPropsSupported

    /** 恢复已缓存的探针结果（账号/位置不变时免重复探针，增量同步更快）。 */
    fun restoreCapabilities(caps: Capabilities, strategy: String?, deadProps: Boolean?) {
        capabilities = caps
        createStrategy = runCatching { DavCreateStrategy.valueOf(strategy.orEmpty()) }
            .getOrDefault(DavCreateStrategy.IF_NONE_MATCH)
        deadPropsSupported = deadProps
        blocked = !caps.supportsMultiDeviceWrite()
    }

    /** 索引类小对象条件 GET 缓存（进程内按地址/前缀/账号分桶）。 */
    private val conditionalCache: ConditionalObjectCache =
        ConditionalObjectCache.forIdentity(
            "webdav:" + sha256Hex(
                "${config.baseUrl}|$prefix|${config.username}"
                    .toByteArray(StandardCharsets.UTF_8)
            )
        )

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        checkWriter()
        validateSyncKey(key)
        return try {
            createObjectRaw(key, bytes) != STATUS_PRECONDITION_FAILED
        } finally {
            conditionalCache.invalidate(key)
        }
    }

    override fun get(key: String): StoredObject? {
        validateSyncKey(key)
        val cached = if (ConditionalObjectCache.isCacheableKey(key)) {
            conditionalCache.get(key)
        } else {
            null
        }
        val result = execute(
            "WebDAV GET", "GET", key,
            headers = cached?.let { conditionalCache.conditionalHeaders(it) }
                ?: emptyMap()
        )
        if (result.status == 404) {
            conditionalCache.invalidate(key)
            return null
        }
        if (result.status == 304) {
            val entry = cached ?: throw SyncException.Integrity(
                "WebDAV GET: 无缓存却收到 304，已隔离: $key"
            )
            return StoredObject(key, entry.bytes.copyOf(), sha256Hex(entry.bytes))
        }
        ensureSuccess("WebDAV GET", result)
        conditionalCache.put(
            key, result.header("etag"), result.header("last-modified"),
            result.body
        )
        return StoredObject(key, result.body, sha256Hex(result.body))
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
        val result = execute(
            "WebDAV GET(range)", "GET", key,
            headers = mapOf("Range" to "bytes=$offset-${offset + length - 1}")
        )
        if (result.status == 404) return null
        if (result.status == 416) return ByteArray(0)
        ensureSuccess("WebDAV GET(range)", result)
        if (result.status == 206) {
            if (!capabilities.rangeRead) capabilities = capabilities.copy(rangeRead = true)
            return result.body
        }
        if (capabilities.rangeRead) {
            capabilities = capabilities.copy(rangeRead = false)
        }
        if (offset >= result.body.size) return ByteArray(0)
        val from = offset.toInt()
        val to = minOf(result.body.size.toLong(), offset + length).toInt()
        return result.body.copyOfRange(from, to)
    }

    override fun head(key: String): ObjectMeta? {
        validateSyncKey(key)
        val entry = try {
            propfindEntry(key)
        } catch (_: SyncException.Capability) {
            headEntry(key)
        } ?: return null
        if (entry.isCollection) return null
        return ObjectMeta(key, entry.sizeBytes, entry.sha256, entry.lastModifiedEpochMilli)
    }

    override fun list(prefix: String): List<ObjectMeta> {
        // Depth: infinity 多数服务禁用，逐级 Depth:1 递归遍历。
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
            val entries = propfindChildren(dir) ?: continue
            for (entry in entries) {
                if (entry.isCollection) {
                    pending.add(entry.key)
                } else if (entry.key.startsWith(prefix)) {
                    result += ObjectMeta(
                        entry.key, entry.sizeBytes, entry.sha256,
                        entry.lastModifiedEpochMilli
                    )
                }
            }
        }
        return result.sortedBy { it.key }
    }

    // listPage 用接口默认实现（基于 list 切片）：WebDAV 无原生游标分页。

    override fun delete(key: String): Boolean {
        checkWriter()
        validateSyncKey(key)
        val result = execute("WebDAV DELETE", "DELETE", key)
        conditionalCache.invalidate(key)
        if (result.status == 404) return false
        ensureSuccess("WebDAV DELETE", result)
        return true
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? =
        try {
            putConditionalRaw(key, bytes, expectedEtag)
        } finally {
            conditionalCache.invalidate(key)
        }

    private fun putConditionalRaw(key: String, bytes: ByteArray, expectedEtag: String?): String? {
        checkWriter()
        validateSyncKey(key)
        val newSha = sha256Hex(bytes)
        val current = try {
            propfindEntry(key)
        } catch (_: SyncException.Capability) {
            headEntry(key)
        }?.takeIf { !it.isCollection }
        if (current == null) {
            if (expectedEtag != null) return null
            val status = createObjectRaw(key, bytes)
            return if (status == STATUS_PRECONDITION_FAILED) {
                if (get(key)?.etag == newSha) newSha else null
            } else {
                newSha
            }
        }
        val currentSha = get(key)?.etag
        if (expectedEtag == null || (expectedEtag != currentSha && expectedEtag != current.serverEtag))
            return if (currentSha == newSha) newSha else null
        if (current.serverEtag == null) throw SyncException.Capability("WebDAV 条件更新缺少强 ETag")
        val status = putObjectRaw(key, bytes, ifMatchEtag = current.serverEtag)
        return if (status == STATUS_PRECONDITION_FAILED) {
            if (get(key)?.etag == newSha) newSha else null
        } else {
            newSha
        }
    }

    /**
     * 实测渠道能力：OPTIONS 看 DAV 支持，再用随机探针对象验证
     * If-None-Match 创建、MOVE Overwrite:F 创建、If-Match 更新、
     * Range、死属性与写后立即可见。探针对象最后清理。
     *
     * 凭据错误抛 [SyncException.Permanent]、网络不通抛
     * [SyncException.Transient]（撤销写入能力）；只有服务端明确
     * 的协议行为才把对应能力记为 false。
     */
    @Synchronized
    fun probeCapabilities(): Capabilities {
        blocked = true
        capabilities = Capabilities(false, false, false, maxObjectBytes = maxBufferedObjectBytes)
        var owned = false
        var tempOwned = false
        ensureBaseCollection()
        val options = execute("WebDAV OPTIONS", "OPTIONS", logicalKey = "", collection = true)
        ensureSuccess("WebDAV OPTIONS", options)
        val probeKey = ".daytrace-probe/" + UUID.randomUUID().toString()
        val tempKey = ".daytrace-probe/" + UUID.randomUUID().toString() + ".tmp"
        var ifNoneMatchOk = false
        var moveOk = false
        var ifMatchOk = false
        var rangeOk = false
        var listVisible = false
        try {
            val first = "daytrace-probe-v1".toByteArray(StandardCharsets.UTF_8)
            ensureParentDirs(probeKey)
            val created = putObjectRaw(probeKey, first, ifNoneMatch = true)
            if (created == STATUS_PRECONDITION_FAILED) {
                throw SyncException.Transient("WebDAV 探针键冲突，请重试探测")
            }
            owned = true
            // If-None-Match 创建：第二次必须被拒且不覆盖。
            val second = putObjectRaw(
                probeKey, "daytrace-probe-overwrite".toByteArray(StandardCharsets.UTF_8),
                ifNoneMatch = true
            )
            ifNoneMatchOk = second == STATUS_PRECONDITION_FAILED &&
                get(probeKey)?.bytes?.contentEquals(first) == true
            // MOVE Overwrite:F 创建：目标已存在必须被拒（412）且不覆盖。
            // 注意：If-None-Match 被忽略时，上面的第二次探针 PUT 已覆盖
            // 探针对象，故以 MOVE 前的实际内容为基准比对，不能假设仍是
            // first，否则会把可用的 MOVE 策略误判为不可用。
            val beforeMove = get(probeKey)?.bytes
            if (putObjectRaw(tempKey, "daytrace-probe-temp".toByteArray(), ifNoneMatch = true) == STATUS_PRECONDITION_FAILED)
                throw SyncException.Capability("WebDAV 临时探针冲突")
            tempOwned = true
            val moveStatus = moveObjectRaw(tempKey, probeKey, overwrite = false)
            moveOk = moveStatus == STATUS_PRECONDITION_FAILED &&
                beforeMove != null &&
                get(probeKey)?.bytes?.contentEquals(beforeMove) == true
            val previous = normalizeEtag(execute("WebDAV HEAD", "HEAD", probeKey).header("etag"))
            if (previous != null) {
                val next = "daytrace-probe-v2".toByteArray()
                val changed = putObjectRaw(probeKey, next, ifMatchEtag = previous)
                val stale = putObjectRaw(probeKey, first, ifMatchEtag = previous)
                ifMatchOk = changed in 200..299 && stale == STATUS_PRECONDITION_FAILED &&
                    get(probeKey)?.bytes?.contentEquals(next) == true
            }
            // Range 与写后立即可见。
            val rangeResult = execute(
                "WebDAV GET(range)", "GET", probeKey,
                headers = mapOf("Range" to "bytes=0-0")
            )
            rangeOk = rangeResult.status == 206 && rangeResult.body.size == 1
            listVisible = list(".daytrace-probe/").any { it.key == probeKey }
            // 死属性读回（head 的 etag 即写入时存的 SHA）。探针内容可能
            // 已被忽略条件头的服务端覆盖，故与当前实际内容比对。
            val current = get(probeKey)?.bytes
            if (current != null && head(probeKey)?.etag == sha256Hex(current)) {
                deadPropsSupported = true
            }
        } finally {
            for (key in listOfNotNull(probeKey.takeIf { owned }, tempKey.takeIf { tempOwned })) {
                val result = execute("WebDAV DELETE(probe)", "DELETE", key)
                if (result.status != 404) ensureSuccess("WebDAV DELETE(probe)", result)
            }
        }
        createStrategy = if (ifNoneMatchOk) DavCreateStrategy.IF_NONE_MATCH else DavCreateStrategy.MOVE_OVERWRITE
        val conditional = (ifNoneMatchOk || moveOk) && ifMatchOk
        capabilities = capabilities.copy(
            conditionalWrite = conditional,
            consistentList = listVisible,
            // 与 S3/OneDrive 同口径：条件创建+更新实测通过才声明原子写。
            atomicWrite = conditional,
            rangeRead = rangeOk
        )
        blocked = !capabilities.supportsMultiDeviceWrite()
        return capabilities
    }

    override fun toString(): String =
        "WebDavSyncAdapter(basePath=$basePath, prefix=$prefix, capabilities=$capabilities)"

    // ---- 内部实现 ----

    private class DavEntry(
        val key: String,
        val isCollection: Boolean,
        val sizeBytes: Long,
        val serverEtag: String?,
        val sha256: String?,
        val lastModifiedEpochMilli: Long?
    )

    /** 按当前策略条件创建：返回状态（201/204 成功，412 已存在）。 */
    private fun createObjectRaw(key: String, bytes: ByteArray): Int =
        when (createStrategy) {
            DavCreateStrategy.MOVE_OVERWRITE -> createViaMove(key, bytes)
            else -> putObjectRaw(key, bytes, ifNoneMatch = true)
        }

    /** PUT 临时对象 + MOVE Overwrite:F 原子创建；目标已存在返回 412 并清理临时对象。 */
    private fun createViaMove(key: String, bytes: ByteArray): Int {
        val dir = key.substringBeforeLast('/', "")
        val tempKey = (if (dir.isEmpty()) "" else "$dir/") +
            ".daytrace-tmp-" + UUID.randomUUID().toString()
        if (putObjectRaw(tempKey, bytes, ifNoneMatch = true) == STATUS_PRECONDITION_FAILED)
            throw SyncException.Capability("WebDAV 临时对象冲突")
        val status = moveObjectRaw(tempKey, key, overwrite = false)
        if (status == STATUS_PRECONDITION_FAILED) {
            try {
                execute("WebDAV DELETE(temp)", "DELETE", tempKey)
            } catch (_: Exception) {
                // 临时对象残留不影响正确性，键带随机后缀且可识别。
            }
            return status
        }
        storeShaProperty(key, sha256Hex(bytes))
        return status
    }

    /**
     * 原始 PUT：可带 If-None-Match / If-Match。返回状态
     * （200/201/204 成功，412 条件不满足），其他失败分类抛异常。
     * 父目录缺失（409）时补建目录后重试一次。
     */
    private fun putObjectRaw(
        key: String,
        bytes: ByteArray,
        ifNoneMatch: Boolean = false,
        ifMatchEtag: String? = null
    ): Int {
        ensureParentDirs(key)
        val headers = mutableMapOf("Content-Type" to "application/octet-stream")
        if (ifNoneMatch) headers["If-None-Match"] = "*"
        if (ifMatchEtag != null) headers["If-Match"] = quotedEtag(ifMatchEtag)
        var result = execute("WebDAV PUT", "PUT", key, headers = headers, body = bytes)
        if (result.status == 409) {
            synchronized(ensuredDirs) { ensuredDirs.clear() }
            ensureParentDirs(key)
            result = execute("WebDAV PUT", "PUT", key, headers = headers, body = bytes)
        }
        if (result.status == STATUS_PRECONDITION_FAILED) return result.status
        ensureSuccess("WebDAV PUT", result)
        storeShaProperty(key, sha256Hex(bytes))
        return result.status
    }

    /** MOVE：返回状态（201/204 成功，412 Overwrite:F 且目标已存在）。 */
    private fun moveObjectRaw(sourceKey: String, destKey: String, overwrite: Boolean): Int {
        ensureParentDirs(destKey)
        val result = execute(
            "WebDAV MOVE", "MOVE", sourceKey,
            headers = mapOf(
                "Destination" to urlFor(destKey).toString(),
                "Overwrite" to if (overwrite) "T" else "F"
            )
        )
        if (result.status == STATUS_PRECONDITION_FAILED) return result.status
        ensureSuccess("WebDAV MOVE", result)
        return result.status
    }

    /** 尽力把内容 SHA 存为死属性；服务不支持时记住结论不再尝试。 */
    private fun storeShaProperty(key: String, sha256: String) {
        if (deadPropsSupported == false) return
        val body = (
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<D:propertyupdate xmlns:D=\"DAV:\" xmlns:daytrace=\"urn:daytrace:sync\">" +
                "<D:set><D:prop><daytrace:sha256>" + sha256 +
                "</daytrace:sha256></D:prop></D:set></D:propertyupdate>"
            ).toByteArray(StandardCharsets.UTF_8)
        try {
            val result = execute(
                "WebDAV PROPPATCH", "PROPPATCH", key,
                headers = mapOf("Content-Type" to "application/xml; charset=utf-8"),
                body = body
            )
            deadPropsSupported = result.status == 207 &&
                String(result.body, StandardCharsets.UTF_8).contains("200")
        } catch (_: SyncException) {
            // 死属性是增强项，失败不影响对象本身；但凭据/网络错误已在 PUT 阶段暴露，
            // 这里只记不支持，避免每次写入多一次失败请求。
            deadPropsSupported = false
        }
    }

    /**
     * 找不到就自动新建：baseUrl 指向的集合不存在时逐级 MKCOL
     * 建出来（如坚果云里新建 DayTrace 文件夹），与 OneDrive
     * AppFolder 自动创建同标准。上层路径（如 Nextcloud 的
     * /remote.php/dav/files/用户）建不了属正常，只要求最终
     * 集合建好或已存在；建不了明确报错，不假装可用。
     */
    private fun ensureBaseCollection() {
        if (basePath.isEmpty()) return
        // 查 baseUrl 集合本身：execute("") 会带上配置前缀，
        // 前缀目录尚不存在时会误判 base 集合不存在且永远验不过。
        val probe = executeAbsolutePath(
            "WebDAV PROPFIND", "PROPFIND", basePath, mapOf("Depth" to "0")
        )
        if (probe.status in 200..299) return
        if (probe.status == 401 || probe.status == 403) {
            ensureSuccess("WebDAV PROPFIND", probe)
        }
        if (probe.status != 404) ensureSuccess("WebDAV PROPFIND", probe)
        var current = ""
        val segments = basePath.trim('/').split("/").filter { it.isNotEmpty() }
        for ((index, segment) in segments.withIndex()) {
            current += "/" + segment
            val result = executeAbsolutePath("WebDAV MKCOL", "MKCOL", current)
            val last = index == segments.lastIndex
            when {
                result.status == 201 || result.status == 405 || result.status == 301 -> Unit
                !last -> Unit // 上层集合多为服务商固定路径，建不了不拦最终集合
                else -> throw SyncException.Permanent(
                    "WebDAV 文件夹不存在且无法自动新建 (HTTP ${result.status})，" +
                        "请确认地址正确，或先在网盘里建好该文件夹"
                )
            }
        }
        val verify = executeAbsolutePath(
            "WebDAV PROPFIND", "PROPFIND", basePath, mapOf("Depth" to "0")
        )
        if (verify.status == 404) {
            throw SyncException.Permanent(
                "WebDAV 文件夹不存在且无法自动新建，请确认地址正确，" +
                    "或先在网盘里建好该文件夹"
            )
        }
        ensureSuccess("WebDAV PROPFIND", verify)
    }

    /** 对站点绝对路径发集合请求（建 baseUrl 集合用）。 */
    private fun executeAbsolutePath(
        op: String, method: String, absolutePath: String,
        headers: Map<String, String> = emptyMap()
    ): HttpSyncResult {
        val portPart = if (baseUrlParsed.port != -1) ":${baseUrlParsed.port}" else ""
        val url = URL(
            "${baseUrlParsed.protocol}://${baseUrlParsed.host}$portPart" +
                percentEncode(absolutePath, keepSlash = true) + "/"
        )
        return httpSyncWithRetry(policy, op, sleeper) {
            httpSyncRequest(
                policy, method, url,
                mapOf("Authorization" to authorization) + headers, null
            )
        }
    }

    /**
     * 逐级 MKCOL 建父目录（405 视为已存在）。
     *
     * 必须连配置前缀一起建：逻辑键的父目录在远端是
     * `prefix/dir`，只建 `dir` 时其父集合（前缀）不存在，
     * 服务端返回 409。此前 409 分支递归调用自身补建同一目录，
     * 前缀缺失时无限递归直至 StackOverflowError。
     * 现在自顶向下迭代创建前缀与父目录的每一级，不递归；
     * 迭代到某一级仍 409 只可能是 baseUrl 指向的集合本身
     * 不存在（其父级不在本适配器可创建范围内），明确报错。
     */
    private fun ensureParentDirs(key: String) {
        val dir = key.substringBeforeLast('/', "")
        val remoteDir = when {
            dir.isEmpty() -> prefix
            prefix.isEmpty() -> dir
            else -> "$prefix/$dir"
        }
        if (remoteDir.isEmpty()) return
        var current = ""
        for (segment in remoteDir.split("/")) {
            current = if (current.isEmpty()) segment else "$current/$segment"
            val already = synchronized(ensuredDirs) { current in ensuredDirs }
            if (already) continue
            val result = executeRemotePath("WebDAV MKCOL", "MKCOL", current)
            when {
                result.status == 201 || result.status == 405 || result.status == 301 ->
                    synchronized(ensuredDirs) { ensuredDirs += current }
                result.status == 409 -> throw SyncException.Permanent(
                    "WebDAV MKCOL: 父集合不存在 (HTTP 409)，" +
                        "请确认 baseUrl 指向已存在的集合"
                )
                else -> {
                    ensureSuccess("WebDAV MKCOL", result)
                    synchronized(ensuredDirs) { ensuredDirs += current }
                }
            }
        }
    }

    /** 对 basePath 下的远端相对路径（已含前缀）发集合请求。 */
    private fun executeRemotePath(op: String, method: String, remotePath: String): HttpSyncResult {
        val path = basePath + "/" + percentEncode(remotePath, keepSlash = true) + "/"
        val portPart = if (baseUrlParsed.port != -1) ":${baseUrlParsed.port}" else ""
        val url = URL("${baseUrlParsed.protocol}://${baseUrlParsed.host}$portPart$path")
        return httpSyncWithRetry(policy, op, sleeper) {
            httpSyncRequest(
                policy, method, url,
                mapOf("Authorization" to authorization),
                null
            )
        }
    }

    /** HEAD 回退取单条目（PROPFIND 不支持时）：无死属性，sha 为 null。 */
    private fun headEntry(key: String): DavEntry? {
        val result = execute("WebDAV HEAD", "HEAD", key)
        if (result.status == 404) return null
        ensureSuccess("WebDAV HEAD", result)
        return DavEntry(
            key = key,
            isCollection = false,
            sizeBytes = result.header("content-length")?.toLongOrNull() ?: 0L,
            serverEtag = normalizeEtag(result.header("etag")),
            sha256 = null,
            lastModifiedEpochMilli = parseHttpDate(result.header("last-modified"))
        )
    }

    /** PROPFIND Depth:0 取单条目；不存在返回 null。 */
    private fun propfindEntry(key: String): DavEntry? {
        val entries = propfind(key, depth = 0) ?: return null
        return entries.firstOrNull { it.key == key } ?: entries.firstOrNull()
    }

    /** PROPFIND Depth:1 取子条目（不含目录自身）；目录不存在返回 null。 */
    private fun propfindChildren(dir: String): List<DavEntry>? {
        val entries = propfind(dir, depth = 1) ?: return null
        return entries.filter { it.key != dir && it.key.isNotEmpty() }
    }

    private fun propfind(logicalKey: String, depth: Int): List<DavEntry>? {
        val body = (
            "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
                "<D:propfind xmlns:D=\"DAV:\" xmlns:daytrace=\"urn:daytrace:sync\"><D:prop>" +
                "<D:resourcetype/><D:getcontentlength/><D:getetag/>" +
                "<D:getlastmodified/><daytrace:sha256/>" +
                "</D:prop></D:propfind>"
            ).toByteArray(StandardCharsets.UTF_8)
        val result = execute(
            "WebDAV PROPFIND", "PROPFIND", logicalKey,
            // 集合 URL 带尾斜杠，避免 Nextcloud/Apache 对无斜杠集合 301 重定向。
            collection = depth == 1 || logicalKey.isEmpty(),
            headers = mapOf(
                "Depth" to depth.toString(),
                "Content-Type" to "application/xml; charset=utf-8"
            ),
            body = body
        )
        if (result.status == 404) return null
        if (result.status == 405) {
            throw SyncException.Capability(
                "WebDAV PROPFIND 不被服务端支持 (HTTP 405)，无法列举/读取元信息"
            )
        }
        ensureSuccess("WebDAV PROPFIND", result)
        val root = parseXmlSecure(result.body, "WebDAV PROPFIND").documentElement
        val entries = mutableListOf<DavEntry>()
        for (response in root.childElements("response")) {
            val href = response.childText("href") ?: continue
            val key = logicalKeyFromHref(href) ?: continue
            var isCollection = false
            var size = 0L
            var serverEtag: String? = null
            var sha: String? = null
            var lastModified: Long? = null
            for (propstat in response.childElements("propstat")) {
                val statusText = propstat.childText("status") ?: ""
                if (!statusText.contains("200")) continue
                val prop = propstat.childElements("prop").firstOrNull() ?: continue
                isCollection = prop.childElements("resourcetype")
                    .firstOrNull()?.childElements("collection")?.isNotEmpty() == true
                size = prop.childText("getcontentlength")?.toLongOrNull() ?: 0L
                serverEtag = normalizeEtag(prop.childText("getetag"))
                sha = prop.childText("sha256")?.trim()?.lowercase(Locale.US)
                    ?.takeIf { isSha256Hex(it) }
                lastModified = parseHttpDate(prop.childText("getlastmodified"))
            }
            entries += DavEntry(
                key = key.trimEnd('/'),
                isCollection = isCollection || href.endsWith("/"),
                sizeBytes = size,
                serverEtag = serverEtag,
                sha256 = sha,
                lastModifiedEpochMilli = lastModified
            )
        }
        return entries
    }

    /** href（绝对 URL 或绝对路径，百分号编码）→ 逻辑键；不在本前缀下返回 null。 */
    private fun logicalKeyFromHref(href: String): String? {
        val path = try {
            if (href.startsWith("http://") || href.startsWith("https://")) {
                URL(href).path
            } else {
                href.substringBefore('?')
            }
        } catch (_: Exception) {
            return null
        }
        val decoded = percentDecode(path).trimEnd('/')
        val rootPath = if (prefix.isEmpty()) basePath else "$basePath/$prefix"
        return when {
            decoded == rootPath -> ""
            decoded.startsWith("$rootPath/") -> decoded.removePrefix("$rootPath/")
            else -> null
        }
    }

    private fun urlFor(logicalKey: String, collection: Boolean = false): URL {
        val remoteKey = prefixedKey(prefix, logicalKey)
        var path = if (remoteKey.isEmpty()) {
            if (basePath.isEmpty()) "/" else basePath
        } else {
            basePath + "/" + percentEncode(remoteKey, keepSlash = true)
        }
        if (collection && !path.endsWith("/")) path += "/" 
        val portPart = if (baseUrlParsed.port != -1) ":${baseUrlParsed.port}" else ""
        return URL("${baseUrlParsed.protocol}://${baseUrlParsed.host}$portPart$path")
    }

    private fun execute(
        op: String,
        method: String,
        logicalKey: String,
        collection: Boolean = false,
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null
    ): HttpSyncResult {
        val url = urlFor(logicalKey, collection)
        return httpSyncWithRetry(policy, op, sleeper) {
            httpSyncRequest(
                policy, method, url,
                headers + ("Authorization" to authorization),
                body
            )
        }
    }

    /** 非 2xx（且非调用方已处理的 404/412）分类抛异常。 */
    private fun ensureSuccess(op: String, result: HttpSyncResult) {
        if (result.status in 200..299) return
        if (result.status == 401) {
            val challenge = result.header("www-authenticate") ?: ""
            if (challenge.contains("Digest", ignoreCase = true) &&
                !challenge.contains("Basic", ignoreCase = true)
            ) {
                throw SyncException.Permanent(
                    "$op: 服务端只提供 Digest 认证，本适配器未实现 Digest；" +
                        "请改用支持 Basic + 应用密码的端点"
                )
            }
        }
        if (result.status == 507) {
            throw SyncException.Permanent("$op: 远端存储空间不足 (HTTP 507)")
        }
        throw httpStatusException(op, result.status)
    }

    private companion object {
        const val STATUS_PRECONDITION_FAILED = 412
    }
}
