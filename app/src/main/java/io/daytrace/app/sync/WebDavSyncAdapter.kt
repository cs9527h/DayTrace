package io.daytrace.app.sync

import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.UUID
import org.w3c.dom.Element

/**
 * WebDAV 同步适配器（Nextcloud / 坚果云 / Apache mod_dav 等）。
 * 纯 Kotlin + HttpURLConnection，无新依赖，兼容 API 26。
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
 * 创建可用 If-None-Match 或 MOVE 任一实现，但更新必须 If-Match
 * 错误 etag 被拒且正确 etag 被立即接受，才声明
 * conditionalWrite=true，否则引擎拒绝多设备写入、降级单写
 * （先查后写，存在竞态窗口）。Apache mod_dav 写入后约 1 秒内发
 * 弱 ETag，If-Match 强比较永不匹配、立即 CAS 必 412，故对它如实
 * 判条件写不足、拒绝多写，不等待 etag 变强冒充可用。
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
    /** 用户已确认该服务支持条件写时显式声明，跳过探测结论。 */
    val assumeConditionalWrite: Boolean = false,
    /** 用户已确认该服务列举强一致时显式声明。 */
    val assumeConsistentList: Boolean = false,
    /** 用户已确认单对象写入原子可见时显式声明（探测无法证明）。 */
    val assumeAtomicWrite: Boolean = false,
    /** 用户已确认该服务支持 Range 读取时显式声明。 */
    val assumeRangeRead: Boolean = false,
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 60_000,
    val maxAttempts: Int = 4,
    val baseRetryDelayMs: Long = 500,
    val maxRetryDelayMs: Long = 30_000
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

/** 条件创建策略，由探测决定；探测前用条件头 + 先查后写兜底。 */
private enum class DavCreateStrategy { IF_NONE_MATCH, MOVE_OVERWRITE, HEAD_CHECK }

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
    @Volatile
    private var deadPropsSupported: Boolean? = null

    @Volatile
    private var createStrategy: DavCreateStrategy = DavCreateStrategy.IF_NONE_MATCH

    /**
     * 当前能力声明。初始保守（或配置 assume*），[probeCapabilities]
     * 实测后更新。不满足多写条件时引擎拒绝多设备写入、降级单写。
     */
    @Volatile
    override var capabilities: Capabilities = Capabilities(
        conditionalWrite = false, // assume* 已废弃：能力只能实测
        consistentList = false,
        atomicWrite = false, // WebDAV 原子写不可探测证明，不声明
        rangeRead = false,
        maxObjectBytes = Int.MAX_VALUE.toLong()
    )
        private set

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        validateSyncKey(key)
        if (!capabilities.conditionalWrite || createStrategy == DavCreateStrategy.HEAD_CHECK) {
            if (head(key) != null) return false
        }
        val status = createObjectRaw(key, bytes)
        return status != STATUS_PRECONDITION_FAILED
    }

    override fun get(key: String): StoredObject? {
        validateSyncKey(key)
        val result = execute("WebDAV GET", "GET", key)
        if (result.status == 404) return null
        ensureSuccess("WebDAV GET", result)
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
        validateSyncKey(key)
        val result = execute("WebDAV DELETE", "DELETE", key)
        if (result.status == 404) return false
        ensureSuccess("WebDAV DELETE", result)
        return true
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? {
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
        val matchesExpected = expectedEtag != null &&
            (expectedEtag == current.sha256 || expectedEtag == current.serverEtag ||
                (current.sha256 == null && expectedEtag == get(key)?.etag))
        if (!matchesExpected) {
            val currentSha = current.sha256 ?: get(key)?.etag
            return if (currentSha == newSha) newSha else null
        }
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
     * [SyncException.Transient]（能力声明保持不变）；只有服务端明确
     * 的协议行为才把对应能力记为 false。assume* 声明不被探测降级。
     */
    fun probeCapabilities(): Capabilities {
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
            putObjectRaw(tempKey, "daytrace-probe-temp".toByteArray(StandardCharsets.UTF_8))
            val moveStatus = moveObjectRaw(tempKey, probeKey, overwrite = false)
            moveOk = moveStatus == STATUS_PRECONDITION_FAILED &&
                beforeMove != null &&
                get(probeKey)?.bytes?.contentEquals(beforeMove) == true
            // If-Match 更新：错误 ETag 必须被拒，且正确 ETag 必须被
            // 立即接受。只验前者会误判：mod_dav 弱 ETag 期间正确
            // etag 也 412，索引刚写完就 CAS 必然假冲突，这类服务
            // 条件写不可靠，须判不足并拒绝多写（安全方向）。
            val wrongMatch = putObjectRaw(
                probeKey, "daytrace-probe-v2".toByteArray(StandardCharsets.UTF_8),
                ifMatchEtag = "daytrace-probe-wrong-etag"
            )
            val serverEtag = try {
                propfindEntry(probeKey)
            } catch (_: SyncException.Capability) {
                headEntry(probeKey)
            }?.serverEtag
            val correctMatch = if (serverEtag != null) {
                putObjectRaw(
                    probeKey,
                    "daytrace-probe-v2".toByteArray(StandardCharsets.UTF_8),
                    ifMatchEtag = serverEtag
                )
            } else {
                null
            }
            ifMatchOk = wrongMatch == STATUS_PRECONDITION_FAILED &&
                correctMatch != null &&
                correctMatch != STATUS_PRECONDITION_FAILED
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
            try {
                execute("WebDAV DELETE(probe)", "DELETE", probeKey)
            } catch (_: Exception) {
                // 清理失败不掩盖探测结论。
            }
            try {
                execute("WebDAV DELETE(probe)", "DELETE", tempKey)
            } catch (_: Exception) {
                // 同上。
            }
        }
        createStrategy = when {
            ifNoneMatchOk -> DavCreateStrategy.IF_NONE_MATCH
            moveOk -> DavCreateStrategy.MOVE_OVERWRITE
            else -> DavCreateStrategy.HEAD_CHECK
        }
        capabilities = capabilities.copy(
            conditionalWrite =
                ((ifNoneMatchOk || moveOk) && ifMatchOk),
            consistentList = listVisible,
            rangeRead = rangeOk,
            // 原子写以 MOVE 不覆盖重命名实测为准（临时对象+rename 路径），
            // 不再接受人工声明；PUT 直写撕裂由索引校验链检测并重试。
            atomicWrite = moveOk
        )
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
        putObjectRaw(tempKey, bytes)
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
