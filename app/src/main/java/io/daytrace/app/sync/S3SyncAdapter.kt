package io.daytrace.app.sync

import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * S3 兼容对象存储适配器（AWS S3 / Cloudflare R2 / MinIO / 阿里云 OSS 等
 * S3 协议端点）。纯 Kotlin + OkHttp，无新依赖，兼容 API 26。
 *
 * 验证程度（如实标注）：仅通过本地 Python mock（实现 SigV4 校验、条件头、
 * ListObjectsV2 分页、multipart 子集）与 AWS 官方 SigV4 已知向量验证；
 * MinIO / R2 / OSS / AWS 真实服务**尚未真实验证**，上线前必须用真实
 * 账号跑 [probeCapabilities] 与契约测试。
 *
 * etag 翻译层：引擎约定 etag = 内容 SHA-256，而 S3 的 ETag 是不透明值
 * （单段为 MD5、多段为复合值）。写入时把 SHA-256 存入 user metadata
 * `x-amz-meta-daytrace-sha256`；[head]/[get] 返回该 SHA（get 时与实算
 * 摘要比对，不符抛 [SyncException.Integrity]）；[putConditional] 接受
 * SHA 形式的 expectedEtag，内部换算为服务端 ETag 做 If-Match。
 * 外部工具写入、无此 metadata 的对象：[head] 的 etag 为 null，
 * [get] 返回实算 SHA，[putConditional] 会先下载校验再条件写。
 * [list] 的 etag 为服务端不透明 ETag（ListObjectsV2 不返回 user
 * metadata），[putConditional] 同样接受这种形式。
 *
 * 探测新建、更新和写后列举。S3 对象存储要求原子可见；此运行时
 * 检查只能发现违约，不能为未经验证的兼容服务提供完整性担保。
 *
 * 凭据只出现在签名头中，不入日志与异常；[S3Config.toString] 脱敏。
 */
data class S3Config(
    /** 端点，如 https://s3.amazonaws.com、https://<account>.r2.cloudflarestorage.com。 */
    val endpoint: String,
    /** 签名区域，如 us-east-1；R2 用 auto，MinIO 常用 us-east-1。 */
    val region: String,
    val bucket: String,
    val accessKeyId: String,
    val secretAccessKey: String,
    /** 临时凭据会话令牌，无则 null。 */
    val sessionToken: String? = null,
    /** 桶内键前缀，隔离本应用数据，如 daytrace/v1；空表示桶根。 */
    val prefix: String = "",
    /** true 为 path-style（endpoint/bucket/key），MinIO 等自建服务常用。 */
    val pathStyle: Boolean = false,
    /**
     * 仅本地测试：允许 http://localhost 明文端点（mock 服务）。
     * 对远程主机无效，生产配置不要打开。
     */
    val allowInsecureLocalhost: Boolean = false,
    /** 超过此大小走 multipart 分片上传。 */
    val multipartThresholdBytes: Long = 16L * 1024 * 1024,
    /** 分片大小；真实 S3 要求除末片外每片 ≥5MiB，默认 8MiB。 */
    val partSizeBytes: Long = 8L * 1024 * 1024,
    val connectTimeoutMs: Int = 8_000,
    val readTimeoutMs: Int = 25_000,
    val maxAttempts: Int = 3,
    val baseRetryDelayMs: Long = 500,
    val maxRetryDelayMs: Long = 8_000
) {
    init {
        require(region.isNotBlank()) { "region 不得为空" }
        require(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,62}").matches(bucket) && ".." !in bucket) {
            "bucket 非法"
        }
        require(accessKeyId.isNotBlank()) { "accessKeyId 不得为空" }
        require(secretAccessKey.isNotBlank()) { "secretAccessKey 不得为空" }
        require(partSizeBytes >= 64L * 1024) { "partSizeBytes 过小" }
        require(multipartThresholdBytes >= partSizeBytes) {
            "multipartThresholdBytes 不得小于 partSizeBytes"
        }
        // 端点合法性（含 HTTPS 强制）在适配器构造时校验并缓存解析结果。
        normalizeSyncPrefix(prefix)
    }

    /** 脱敏 toString：密钥与令牌绝不完整出现。 */
    override fun toString(): String =
        "S3Config(endpoint=$endpoint, region=$region, bucket=$bucket," +
            " accessKeyId=${maskCredential(accessKeyId)}," +
            " secretAccessKey=${maskCredential(secretAccessKey)}," +
            " sessionToken=${maskCredential(sessionToken)}," +
            " prefix=$prefix, pathStyle=$pathStyle)"
}

/**
 * AWS Signature Version 4 签名器（纯 Kotlin 实现）。
 * canonical URI 使用单次百分号编码（S3 语义，不同于其他 AWS 服务的双重编码）。
 */
internal object S3SigV4 {

    /** 构造 canonical request（暴露给已知向量测试逐字比对）。 */
    fun canonicalRequest(
        method: String,
        canonicalUri: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        payloadHashHex: String
    ): String {
        val canonicalQuery = query.entries
            .map { percentEncode(it.key) to percentEncode(it.value) }
            .sortedWith(compareBy({ it.first }, { it.second }))
            .joinToString("&") { "${it.first}=${it.second}" }
        val sortedHeaders = headers.entries
            .map { it.key.lowercase(Locale.US) to it.value.trim().replace(Regex("\\s+"), " ") }
            .sortedBy { it.first }
        val canonicalHeaders = sortedHeaders.joinToString("") { "${it.first}:${it.second}\n" }
        val signedHeaders = sortedHeaders.joinToString(";") { it.first }
        return method.uppercase(Locale.US) + "\n" +
            canonicalUri + "\n" +
            canonicalQuery + "\n" +
            canonicalHeaders + "\n" +
            signedHeaders + "\n" +
            payloadHashHex
    }

    /** 生成 Authorization 头值。headers 必须已含 host 与 x-amz-* 待签头。 */
    fun authorizationHeader(
        method: String,
        canonicalUri: String,
        query: Map<String, String>,
        headers: Map<String, String>,
        payloadHashHex: String,
        accessKeyId: String,
        secretAccessKey: String,
        region: String,
        amzDate: String,
        service: String = "s3"
    ): String {
        val dateStamp = amzDate.substring(0, 8)
        val scope = "$dateStamp/$region/$service/aws4_request"
        val canonical = canonicalRequest(method, canonicalUri, query, headers, payloadHashHex)
        val stringToSign = "AWS4-HMAC-SHA256\n$amzDate\n$scope\n" + sha256Hex(canonical)
        var key = hmac(("AWS4" + secretAccessKey).toByteArray(StandardCharsets.UTF_8), dateStamp)
        key = hmac(key, region)
        key = hmac(key, service)
        key = hmac(key, "aws4_request")
        val signature = hmac(key, stringToSign).joinToString("") { "%02x".format(it) }
        val signedHeaders = headers.keys
            .map { it.lowercase(Locale.US) }
            .sorted()
            .joinToString(";")
        return "AWS4-HMAC-SHA256 Credential=$accessKeyId/$scope," +
            " SignedHeaders=$signedHeaders, Signature=$signature"
    }

    private fun hmac(key: ByteArray, data: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data.toByteArray(StandardCharsets.UTF_8))
    }
}

/**
 * S3 适配器。所有方法同步阻塞，调用方放后台线程。
 * [clock] 与 [sleeper] 可注入以便测试（签名时间、退避不真实等待）。
 */
class S3SyncAdapter(
    private val config: S3Config,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: (Long) -> Unit = { Thread.sleep(it) }
) : SyncAdapter {

    // 端点规范化：没写协议补 https；填了桶域名
    // （bucket.s3.bitiful.net）剥掉桶名前缀，避免虚拟主机式
    // 拼成 bucket.bucket.host。
    private val endpointUrl: URL = run {
        var raw = config.endpoint.trim().trimEnd('/')
        if (!raw.contains("://")) raw = "https://$raw"
        val parsed = requireSecureEndpoint(
            raw, config.allowInsecureLocalhost, "S3 endpoint"
        )
        val host = parsed.host.lowercase(Locale.US)
        val bucketPrefix = config.bucket.lowercase(Locale.US) + "."
        // Only strip an unambiguous bucket-qualified service host. A bucket
        // called "s3" must not turn s3.bitiful.net into bitiful.net.
        val service = if (!host.startsWith("s3.") && host.startsWith(bucketPrefix)) {
            host.removePrefix(bucketPrefix)
        } else host
        val path = if (parsed.path == "/${config.bucket}") "" else parsed.path
        URL(parsed.protocol, service, parsed.port, path)
    }
    private val bitiful = endpointUrl.host == "s3.bitiful.net"
    val effectiveRegion: String = when {
        bitiful -> "cn-east-1"
        endpointUrl.host.endsWith(".r2.cloudflarestorage.com") -> "auto"
        else -> config.region.trim()
    }

    /** 实际寻址方式；探针失败时自动翻转重试一次并记住。 */
    @Volatile var effectivePathStyle: Boolean = config.pathStyle
        private set
    private val prefix: String = normalizeSyncPrefix(config.prefix)
    private val policy = HttpSyncPolicy(
        connectTimeoutMs = config.connectTimeoutMs,
        readTimeoutMs = config.readTimeoutMs,
        maxAttempts = config.maxAttempts,
        baseRetryDelayMs = config.baseRetryDelayMs,
        maxRetryDelayMs = config.maxRetryDelayMs
    )

    /**
     * 当前能力声明。初始为保守值，
     * [probeCapabilities] 实测后更新；Range 实测成功也会更新 rangeRead。
     */
    @Volatile
    override var capabilities: Capabilities = Capabilities(
        conditionalWrite = false,
        consistentList = false,
        atomicWrite = false,
        rangeRead = false,
        // 接口以 ByteArray 传本体，单对象实际上限受内存约束。
        maxObjectBytes = maxBufferedObjectBytes
    )
        private set

    @Volatile private var blocked = false
    private fun checkWriter() {
        if (blocked) throw SyncException.Capability("未通过写入探测，已暂停")
    }

    /** 索引类小对象条件 GET 缓存（进程内按端点/桶/前缀/账号分桶）。 */
    private val conditionalCache: ConditionalObjectCache =
        ConditionalObjectCache.forIdentity(
            "s3:" + sha256Hex(
                "$endpointUrl|${config.bucket}|$prefix|${config.accessKeyId}"
                    .toByteArray(StandardCharsets.UTF_8)
            )
        )

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        checkWriter()
        validateSyncKey(key)
        checkSize(bytes)
        return try {
            putObjectRaw(
                prefixedKey(prefix, key), bytes,
                ifNoneMatch = true, ifMatchEtag = null
            ) != STATUS_PRECONDITION_FAILED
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
            "S3 GET", "GET", prefixedKey(prefix, key),
            headers = cached?.let { conditionalCache.conditionalHeaders(it) }
                ?: emptyMap()
        )
        if (result.status == 404) {
            conditionalCache.invalidate(key)
            return null
        }
        if (result.status == 304) {
            // 服务端确认未变化才复用；无缓存却回 304 是服务端异常。
            val entry = cached ?: throw SyncException.Integrity(
                "S3 GET: 无缓存却收到 304，已隔离: $key"
            )
            return StoredObject(key, entry.bytes.copyOf(), sha256Hex(entry.bytes))
        }
        ensureSuccess("S3 GET", result)
        val actualSha = sha256Hex(result.body)
        val declaredSha = result.header(META_SHA256_HEADER)?.lowercase(Locale.US)
        if (declaredSha != null && declaredSha != actualSha) {
            conditionalCache.invalidate(key)
            throw SyncException.Integrity(
                "S3 GET: 对象内容与写入时 SHA-256 不符，远端对象可能已损坏: $key"
            )
        }
        conditionalCache.put(
            key, result.header("etag"), result.header("last-modified"),
            result.body
        )
        return StoredObject(key, result.body, actualSha)
    }

    /**
     * Range 分段下载（断点续传用）。对象不存在返回 null；offset 超出
     * 对象末尾返回空数组；服务端忽略 Range 返回整对象时本地切片并
     * 把 rangeRead 能力降为 false 如实声明。
     */
    fun getRange(key: String, offset: Long, length: Long): ByteArray? {
        validateSyncKey(key)
        require(offset >= 0) { "offset 不得为负" }
        require(length > 0) { "length 必须为正数" }
        val end = offset + length - 1
        val result = execute(
            "S3 GET(range)", "GET", prefixedKey(prefix, key),
            headers = mapOf("Range" to "bytes=$offset-$end")
        )
        if (result.status == 404) return null
        if (result.status == 416) return ByteArray(0)
        ensureSuccess("S3 GET(range)", result)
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
        if (offset >= result.body.size) return ByteArray(0)
        val from = offset.toInt()
        val to = minOf(result.body.size.toLong(), offset + length).toInt()
        return result.body.copyOfRange(from, to)
    }

    override fun head(key: String): ObjectMeta? {
        validateSyncKey(key)
        val result = execute("S3 HEAD", "HEAD", prefixedKey(prefix, key))
        if (result.status == 404) return null
        ensureSuccess("S3 HEAD", result)
        val size = result.header("content-length")?.toLongOrNull() ?: 0L
        // etag 只返回写入时存的 SHA-256；外部对象无此 metadata 时为 null，
        // 不冒充服务端 ETag 为内容摘要。
        val sha = result.header(META_SHA256_HEADER)?.lowercase(Locale.US)
            ?.takeIf { isSha256Hex(it) }
        return ObjectMeta(
            key = key,
            sizeBytes = size,
            etag = sha,
            lastModifiedEpochMilli = parseHttpDate(result.header("last-modified"))
        )
    }

    override fun list(prefix: String): List<ObjectMeta> {
        val result = mutableListOf<ObjectMeta>()
        var cursor: String? = null
        while (true) {
            val page = listPage(prefix, cursor, LIST_PAGE_SIZE)
            result += page.metas
            cursor = page.nextCursor ?: break
        }
        return result
    }

    override fun listPage(prefix: String, cursor: String?, limit: Int): ListPage {
        require(limit > 0) { "limit 必须为正数" }
        val remotePrefix = prefixedKey(this.prefix, prefix)
        val query = mutableMapOf(
            "list-type" to "2",
            "prefix" to remotePrefix,
            "max-keys" to minOf(limit, LIST_PAGE_SIZE).toString()
        )
        if (cursor != null) {
            // 原生分页：start-after 以完整远端键为界，与接口游标语义一致。
            query["start-after"] = prefixedKey(this.prefix, cursor)
        }
        val result = execute("S3 LIST", "GET", remoteKey = null, query = query)
        ensureSuccess("S3 LIST", result)
        val root = parseXmlSecure(result.body, "S3 LIST").documentElement
        val metas = mutableListOf<ObjectMeta>()
        var lastRawLogicalKey: String? = null
        for (contents in root.childElements("Contents")) {
            val remoteKey = contents.childText("Key") ?: continue
            lastRawLogicalKey = stripSyncPrefix(this.prefix, remoteKey)
            val logicalKey = stripSyncPrefix(this.prefix, remoteKey) ?: continue
            // 跳过目录占位对象与不属于请求前缀的键（防御服务端实现差异）。
            if (logicalKey.isEmpty() || logicalKey.endsWith("/") ||
                !logicalKey.startsWith(prefix)
            ) {
                continue
            }
            metas += ObjectMeta(
                key = logicalKey,
                sizeBytes = contents.childText("Size")?.toLongOrNull() ?: 0L,
                // ListObjectsV2 不返回 user metadata，此处为服务端不透明 ETag。
                etag = normalizeEtag(contents.childText("ETag")),
                lastModifiedEpochMilli = parseIso8601(contents.childText("LastModified"))
            )
        }
        val truncated = root.childText("IsTruncated")?.trim() == "true"
        // 本页全被过滤（目录占位等）时用最后一个原始键推进游标，避免误判穷尽。
        val nextCursor = if (truncated) {
            metas.lastOrNull()?.key ?: lastRawLogicalKey
        } else {
            null
        }
        return ListPage(metas, nextCursor)
    }

    override fun delete(key: String): Boolean {
        checkWriter()
        validateSyncKey(key)
        // S3 DELETE 对不存在对象也返回 204，必须先 HEAD 区分契约语义。
        if (head(key) == null) {
            conditionalCache.invalidate(key)
            return false
        }
        val result = execute("S3 DELETE", "DELETE", prefixedKey(prefix, key))
        conditionalCache.invalidate(key)
        if (result.status == 404) return false
        ensureSuccess("S3 DELETE", result)
        return true
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? =
        try {
            putConditionalRaw(key, bytes, expectedEtag)
        } finally {
            // 无论写成、冲突还是响应丢失，旧 etag 都不再可信，
            // 下次 GET 全量读回重新登记，绝不凭旧缓存判 304。
            conditionalCache.invalidate(key)
        }

    private fun putConditionalRaw(key: String, bytes: ByteArray, expectedEtag: String?): String? {
        checkWriter()
        validateSyncKey(key)
        checkSize(bytes)
        val remoteKey = prefixedKey(prefix, key)
        val newSha = sha256Hex(bytes)
        val headResult = execute("S3 HEAD", "HEAD", remoteKey)
        if (headResult.status == 404) {
            if (expectedEtag != null) return null
            val status = putObjectRaw(remoteKey, bytes, ifNoneMatch = true, ifMatchEtag = null)
            return if (status == STATUS_PRECONDITION_FAILED) {
                // 并发创建：若对方写的正是同一内容，视为已达成目标状态。
                if (currentSha(key) == newSha) newSha else null
            } else {
                newSha
            }
        }
        ensureSuccess("S3 HEAD", headResult)
        val serverEtag = normalizeEtag(headResult.header("etag"))
            ?: throw SyncException.Capability("S3 条件更新缺少强 ETag")
        val actual = currentSha(key)
        // expectedEtag 可为内容 SHA（引擎约定）或服务端 ETag（list 返回形式）。
        val matchesExpected = expectedEtag != null &&
            (expectedEtag == actual || expectedEtag == serverEtag)
        if (!matchesExpected) {
            // 已是目标内容（响应丢失后重试/并发写了相同内容）：幂等成功。
            val current = actual
            return if (current == newSha) newSha else null
        }
        val status = putObjectRaw(remoteKey, bytes, ifNoneMatch = false, ifMatchEtag = serverEtag)
        return if (status == STATUS_PRECONDITION_FAILED) {
            if (currentSha(key) == newSha) newSha else null
        } else {
            newSha
        }
    }

    /** 随机键验证拒绝重复创建、有效更新、拒绝过期版本与列举。 */
    /** 恢复已缓存的探针结果；分片条件完成仍在首次大对象时实测。 */
    fun restoreCapabilities(caps: Capabilities) {
        capabilities = caps
        blocked = !caps.supportsMultiDeviceWrite()
    }

    @Synchronized
    fun probeCapabilities(): Capabilities {
        val initial = effectivePathStyle
        val first = try {
            val caps = probeOnce()
            if (caps.supportsMultiDeviceWrite() || !canFlip()) return caps
            // Ignored conditions can be route-specific. Re-run the exact same
            // checks on the alternate host. Unsafe results never enable writes.
            null
        } catch (e: SyncException) {
            if (!canFlip() || e is SyncException.Integrity ||
                "InvalidAccessKeyId" in e.message.orEmpty()) throw e
            e
        }
        effectivePathStyle = !initial
        try {
            return probeOnce()
        } catch (other: SyncException) {
            effectivePathStyle = initial
            blocked = true
            // Prefer an actual service error to a DNS/TLS error on fallback.
            if (first != null && "HTTP" in first.message.orEmpty() &&
                "HTTP" !in other.message.orEmpty()) throw first
            throw other
        }
    }

    private fun canFlip(): Boolean = endpointUrl.protocol == "https" &&
        (effectivePathStyle.not() || ('.' !in config.bucket &&
            config.bucket.matches(Regex("[a-z0-9][a-z0-9-]{1,61}[a-z0-9]"))))

    private fun probeOnce(): Capabilities {
        blocked = true
        capabilities = Capabilities(false, false, false, maxObjectBytes = maxBufferedObjectBytes)
        completionVerified = false
        var owned = false
        val probeKey = ".daytrace-probe/" + UUID.randomUUID().toString()
        val remoteKey = prefixedKey(prefix, probeKey)
        var conditionalCreate = false
        var conditionalUpdate = false
        var rangeOk = false
        var listVisible = false
        ensureBucket()
        try {
            val first = "daytrace-probe-v1".toByteArray(StandardCharsets.UTF_8)
            val created = putObjectRaw(remoteKey, first, ifNoneMatch = true, ifMatchEtag = null)
            if (created == STATUS_PRECONDITION_FAILED) {
                throw SyncException.Transient("S3 探针键冲突，请重试探测")
            }
            owned = true
            // 条件创建：第二次 If-None-Match 必须被拒且内容不被覆盖。
            val second = putObjectRaw(
                remoteKey, "daytrace-probe-overwrite".toByteArray(StandardCharsets.UTF_8),
                ifNoneMatch = true, ifMatchEtag = null
            )
            val afterSecond = get(probeKey)
            conditionalCreate = second == STATUS_PRECONDITION_FAILED &&
                afterSecond != null && afterSecond.bytes.contentEquals(first)
            val current = execute("S3 HEAD", "HEAD", remoteKey)
            ensureSuccess("S3 HEAD", current)
            val original = normalizeEtag(current.header("etag"))
            if (conditionalCreate && original != null) {
                val next = "daytrace-probe-v2".toByteArray()
                val changed = putObjectRaw(remoteKey, next, false, original)
                val stale = putObjectRaw(remoteKey, first, false, original)
                conditionalUpdate = changed in 200..299 && stale == STATUS_PRECONDITION_FAILED &&
                    get(probeKey)?.bytes?.contentEquals(next) == true
            }
            // Range：请求首字节应得 206 且长度为 1。
            val rangeResult = execute(
                "S3 GET(range)", "GET", remoteKey,
                headers = mapOf("Range" to "bytes=0-0")
            )
            rangeOk = rangeResult.status == 206 && rangeResult.body.size == 1
            // 写后立即可见（列举一致性观测）。
            listVisible = list(".daytrace-probe/").any { it.key == probeKey }
        } finally {
            if (owned) {
                // 清理失败不掩盖探针主错误/结果，残留探针对象无害。
                runCatching {
                    val deletion = execute("S3 DELETE(probe)", "DELETE", remoteKey)
                    if (deletion.status != 404) {
                        ensureSuccess("S3 DELETE(probe)", deletion)
                    }
                }
            }
        }
        capabilities = capabilities.copy(
            conditionalWrite = conditionalCreate && conditionalUpdate,
            consistentList = listVisible,
            atomicWrite = conditionalCreate && conditionalUpdate,
            rangeRead = rangeOk
        )
        blocked = !capabilities.supportsMultiDeviceWrite()
        return capabilities
    }

    /**
     * 找不到就自动新建：存储桶不存在时尝试建桶（与 OneDrive
     * AppFolder 自动创建同标准）。桶名被他人占用、没有建桶
     * 权限时明确报错说明下一步，不假装可用。
     */
    fun ensureBucket() {
        val head = execute("S3 HEAD(bucket)", "HEAD", null)
        if (head.status in 200..299) return
        // 403 多为桶存在但子账户无 HeadBucket 权限（缤纷云等）：
        // 不误建桶，继续探针读写验证。
        if (head.status == 403) return
        // A missing route is not authorisation to create a new Bitiful bucket.
        if (bitiful && head.status == 404) {
            throw SyncException.Permanent("S3 HEAD(bucket) HTTP 404 code=NoSuchBucket")
        }
        if (head.status != 404) {
            ensureSuccess("S3 HEAD(bucket)", head)
        }
        // us-east-1 与 R2 的 auto 不带 LocationConstraint，其余区域必须带。
        val body = if (effectiveRegion == "us-east-1" || effectiveRegion == "auto" ||
            effectiveRegion == "cn-east-1") {
            ByteArray(0)
        } else {
            ("<CreateBucketConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
                "<LocationConstraint>" + xmlEscape(effectiveRegion) +
                "</LocationConstraint></CreateBucketConfiguration>")
                .toByteArray(StandardCharsets.UTF_8)
        }
        val created = execute(
            "S3 CreateBucket", "PUT", null,
            headers = mapOf("Content-Type" to "application/xml"),
            body = body
        )
        if (created.status in 200..299) return
        when (s3ErrorCode(created.body)) {
            // 已是自己的桶（HEAD 403 多为无 HeadBucket 权限）：继续探针验证读写。
            "BucketAlreadyOwnedByYou" -> return
            "BucketAlreadyExists" -> throw SyncException.Permanent(
                "存储桶名已被占用，请换一个桶名后重试"
            )
            "AccessDenied", "InvalidAccessKeyId", "SignatureDoesNotMatch" ->
                throw SyncException.Permanent(
                    "存储桶不存在，且当前密钥没有建桶权限；" +
                        "请先在服务商控制台建好桶，或换有权限的密钥"
                )
            else -> ensureSuccess("S3 CreateBucket", created)
        }
    }

    override fun toString(): String =
        "S3SyncAdapter(bucket=${config.bucket}, prefix=$prefix, capabilities=$capabilities)"

    // ---- 内部实现 ----

    private fun checkSize(bytes: ByteArray) {
        if (bytes.size.toLong() > capabilities.maxObjectBytes) {
            throw SyncException.Capability("对象超过渠道单对象上限: ${bytes.size} 字节")
        }
    }

    /** 读取当前对象内容 SHA（无对象返回 null），用于条件写收敛判定。 */
    private fun currentSha(key: String): String? = get(key)?.etag

    /**
     * 原始条件写：返回 HTTP 状态（200 成功 / 412 条件不满足），
     * 其他失败按分类抛异常。大对象走 multipart，条件头加在 Complete 上。
     */
    private fun putObjectRaw(
        remoteKey: String,
        bytes: ByteArray,
        ifNoneMatch: Boolean,
        ifMatchEtag: String?
    ): Int {
        val conditionalHeaders = mutableMapOf<String, String>()
        if (ifNoneMatch) conditionalHeaders["If-None-Match"] = "*"
        if (ifMatchEtag != null) conditionalHeaders["If-Match"] = quotedEtag(ifMatchEtag)
        return if (bytes.size.toLong() > config.multipartThresholdBytes) {
            verifyCompletionConditions()
            putMultipart(remoteKey, bytes, conditionalHeaders)
        } else {
            val headers = conditionalHeaders + mapOf(
                "Content-Type" to "application/octet-stream",
                META_SHA256_HEADER to sha256Hex(bytes)
            )
            val result = execute(
                "S3 PUT", "PUT", remoteKey, headers = headers, body = bytes,
                // 带条件头时 409 是条件冲突（等价 412），直接返回
                // 上层判定，不退避重试白等；无条件写才重试 409。
                extraRetryable = if (conditionalHeaders.isEmpty()) {
                    setOf(409)
                } else {
                    emptySet()
                }
            )
            if (result.status == STATUS_PRECONDITION_FAILED) return result.status
            // 部分兼容服务（缤纷云等）条件冲突回 409 而非 412。
            if (isConditionalConflict(result, conditionalHeaders)) {
                return STATUS_PRECONDITION_FAILED
            }
            ensureSuccess("S3 PUT", result)
            result.status
        }
    }

    private fun isConditionalConflict(response: HttpSyncResult, headers: Map<String, String>): Boolean =
        response.status == 409 && headers.isNotEmpty() && s3ErrorCode(response.body) in
            setOf(null, "ConditionalRequestConflict", "PreconditionFailed", "ObjectAlreadyExists")

    @Volatile private var completionVerified = false

    // PUT support does not imply CompleteMultipartUpload enforces the same headers.
    // Test inexpensive single-part completions on an isolated key before real parts.
    @Synchronized private fun verifyCompletionConditions() {
        if (completionVerified) return
        val key = ".daytrace-probe/" + UUID.randomUUID()
        val remote = prefixedKey(prefix, key)
        val baseline = "completion".toByteArray()
        val replacement = "replacement".toByteArray()
        if (putObjectRaw(remote, baseline, true, null) == STATUS_PRECONDITION_FAILED)
            throw SyncException.Capability("S3 分片探针冲突")
        try {
            for (condition in listOf(mapOf("If-None-Match" to "*"),
                mapOf("If-Match" to quotedEtag("not-a-match")))) {
                if (putMultipart(remote, replacement, condition) != STATUS_PRECONDITION_FAILED ||
                    get(key)?.bytes?.contentEquals(baseline) != true) {
                    blocked = true
                    capabilities = capabilities.copy(conditionalWrite = false)
                    throw SyncException.Capability("S3 分片提交不支持条件写入")
                }
            }
        } finally {
            // 清理失败不掩盖分片条件验证的主错误。
            runCatching {
                val result = execute("S3 DELETE(probe)", "DELETE", remote)
                if (result.status != 404) ensureSuccess("S3 DELETE(probe)", result)
            }
        }
        completionVerified = true
    }

    /** Multipart 分片上传：Initiate → 逐片 PUT（各自重试）→ Complete（带条件头）；失败 Abort 清理。 */
    private fun putMultipart(
        remoteKey: String,
        bytes: ByteArray,
        conditionalHeaders: Map<String, String>
    ): Int {
        val initiate = execute(
            "S3 multipart initiate", "POST", remoteKey,
            query = mapOf("uploads" to ""),
            headers = mapOf(META_SHA256_HEADER to sha256Hex(bytes))
        )
        ensureSuccess("S3 multipart initiate", initiate)
        val uploadId = parseXmlSecure(initiate.body, "S3 multipart initiate")
            .documentElement.childText("UploadId")
            ?: throw SyncException.Integrity("S3 multipart initiate: 响应缺少 UploadId")
        try {
            val partEtags = mutableListOf<Pair<Int, String>>()
            var offset = 0
            var partNumber = 1
            while (offset < bytes.size) {
                val end = minOf(bytes.size.toLong(), offset + config.partSizeBytes).toInt()
                val part = bytes.copyOfRange(offset, end)
                val partResult = execute(
                    "S3 multipart part", "PUT", remoteKey,
                    query = mapOf(
                        "partNumber" to partNumber.toString(),
                        "uploadId" to uploadId
                    ),
                    body = part
                )
                ensureSuccess("S3 multipart part", partResult)
                val etag = normalizeEtag(partResult.header("etag"))
                    ?: throw SyncException.Integrity("S3 multipart part: 响应缺少 ETag")
                partEtags += partNumber to etag
                offset = end
                partNumber++
            }
            val completeBody = buildString {
                append("<CompleteMultipartUpload>")
                for ((number, etag) in partEtags) {
                    append("<Part><PartNumber>").append(number)
                        .append("</PartNumber><ETag>\"").append(xmlEscape(etag))
                        .append("\"</ETag></Part>")
                }
                append("</CompleteMultipartUpload>")
            }.toByteArray(StandardCharsets.UTF_8)
            val complete = execute(
                "S3 multipart complete", "POST", remoteKey,
                query = mapOf("uploadId" to uploadId),
                headers = conditionalHeaders + ("Content-Type" to "application/xml"),
                body = completeBody,
                // 同 putObjectRaw：条件冲突 409 直接按 412 语义返回。
                extraRetryable = if (conditionalHeaders.isEmpty()) {
                    setOf(409)
                } else {
                    emptySet()
                }
            )
            if (complete.status == STATUS_PRECONDITION_FAILED ||
                isConditionalConflict(complete, conditionalHeaders)
            ) {
                abortMultipart(remoteKey, uploadId)
                return STATUS_PRECONDITION_FAILED
            }
            if (complete.status == 404) {
                // Complete 已成功但响应丢失时重试会得到 NoSuchUpload(404)：
                // 读回元信息确认目标对象已是本次内容则视为成功收敛。
                val headResult = execute("S3 HEAD", "HEAD", remoteKey)
                val landedSha = headResult.header(META_SHA256_HEADER)
                    ?.lowercase(Locale.US)
                if (headResult.status in 200..299 && landedSha == sha256Hex(bytes)) {
                    return 200
                }
                if (headResult.status in 200..299 &&
                    conditionalHeaders.isNotEmpty()
                ) {
                    return STATUS_PRECONDITION_FAILED
                }
            }
            ensureSuccess("S3 multipart complete", complete)
            // S3 Complete 可能 200 内嵌 <Error>，必须检查。
            val embeddedCode = embeddedErrorCode(complete.body)
            if (embeddedCode != null) {
                abortMultipart(remoteKey, uploadId)
                throw classifyS3Error("S3 multipart complete", complete.status, embeddedCode)
            }
            return complete.status
        } catch (e: SyncException) {
            abortMultipart(remoteKey, uploadId)
            throw e
        }
    }

    private fun abortMultipart(remoteKey: String, uploadId: String) {
        try {
            execute(
                "S3 multipart abort", "DELETE", remoteKey,
                query = mapOf("uploadId" to uploadId)
            )
        } catch (_: Exception) {
            // 尽力而为：残留分片由桶生命周期规则清理，不掩盖原始错误。
        }
    }

    /** Complete 响应体若含 <Error><Code> 返回错误码，否则 null。 */
    private fun embeddedErrorCode(body: ByteArray): String? {
        if (body.isEmpty()) return null
        return try {
            val root = parseXmlSecure(body, "S3 multipart complete").documentElement
            if (root.localName == "Error") root.childText("Code") else null
        } catch (_: SyncException) {
            null
        }
    }

    /** 非 2xx（且非调用方已处理的 404/412）按 S3 错误码分类抛异常。 */
    private fun ensureSuccess(op: String, result: HttpSyncResult) {
        if (result.status in 200..299) return
        throw classifyS3Error(op, result.status, s3ErrorCode(result.body))
    }

    private fun classifyS3Error(op: String, status: Int, code: String?): SyncException =
        when (code) {
            "SlowDown", "RequestTimeout", "InternalError", "ServiceUnavailable",
            "OperationAborted", "ConditionalRequestConflict" ->
                SyncException.Transient("$op: 服务端瞬时失败 (HTTP $status code=$code)，已退避重试")
            "RequestTimeTooSkewed" -> SyncException.Permanent(
                "$op: 设备时间与服务端偏差过大 (HTTP $status code=$code)，请校准系统时间"
            )
            "NoSuchBucket" -> SyncException.Permanent(
                "$op: 桶不存在 (HTTP $status code=$code)，请检查 bucket 与 endpoint 配置"
            )
            "InvalidAccessKeyId", "SignatureDoesNotMatch", "AccessDenied",
            "InvalidObjectState", "EntityTooLarge" ->
                SyncException.Permanent("$op: 请求被拒绝 (HTTP $status code=$code)，请检查凭据与权限")
            else -> httpStatusException(op, status, code)
        }

    private fun s3ErrorCode(body: ByteArray): String? {
        if (body.isEmpty()) return null
        return try {
            parseXmlSecure(body, "S3 error").documentElement.childText("Code")
        } catch (_: SyncException) {
            null
        }
    }

    /**
     * 构造并签名请求（含重试，每次尝试重新签名）。
     * remoteKey 为 null 表示桶级操作（ListObjectsV2）。
     */
    internal var transport: (HttpSyncPolicy, String, URL, Map<String, String>, ByteArray?) -> HttpSyncResult =
        ::httpSyncRequest

    private fun execute(
        op: String,
        method: String,
        remoteKey: String?,
        query: Map<String, String> = emptyMap(),
        headers: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        extraRetryable: Set<Int> = emptySet()
    ): HttpSyncResult {
        val canonicalUri = canonicalUri(remoteKey)
        val url = buildUrl(canonicalUri, query)
        val payloadHash = sha256Hex(body ?: ByteArray(0))
        return httpSyncWithRetry(policy, op, sleeper, extraRetryable) {
            val amzDate = formatAmzDate(clock())
            val signedHeaders = mutableMapOf(
                "host" to hostHeader(),
                "x-amz-content-sha256" to payloadHash,
                "x-amz-date" to amzDate
            )
            config.sessionToken?.let { signedHeaders["x-amz-security-token"] = it }
            for ((name, value) in headers) {
                signedHeaders[name.lowercase(Locale.US)] = value
            }
            val authorization = S3SigV4.authorizationHeader(
                method = method,
                canonicalUri = canonicalUri,
                query = query,
                headers = signedHeaders,
                payloadHashHex = payloadHash,
                accessKeyId = config.accessKeyId,
                secretAccessKey = config.secretAccessKey,
                region = effectiveRegion,
                amzDate = amzDate
            )
            val wireHeaders = signedHeaders.toMutableMap()
            wireHeaders.remove("host") // Host 由 OkHttp 按 URL 生成
            wireHeaders["Authorization"] = authorization
            transport(policy, method, url, wireHeaders, body)
        }
    }

    /** canonical URI：endpoint 路径 + （path-style 时桶名）+ 远端键，单次编码。 */
    private fun canonicalUri(remoteKey: String?): String {
        val basePath = endpointUrl.path.trimEnd('/')
        val segments = mutableListOf<String>()
        if (basePath.isNotEmpty()) segments += basePath.trimStart('/')
        if (effectivePathStyle) segments += config.bucket
        if (remoteKey != null) segments += remoteKey
        if (segments.isEmpty()) return "/"
        return "/" + percentEncode(segments.joinToString("/"), keepSlash = true)
    }

    private fun hostHeader(): String {
        val host = if (effectivePathStyle) {
            endpointUrl.host
        } else {
            config.bucket + "." + endpointUrl.host
        }
        val port = endpointUrl.port
        val defaultPort = if (endpointUrl.protocol == "https") 443 else 80
        return if (port != -1 && port != defaultPort) "$host:$port" else host
    }

    private fun buildUrl(canonicalUri: String, query: Map<String, String>): URL {
        val sb = StringBuilder()
        sb.append(endpointUrl.protocol).append("://").append(hostHeader())
        sb.append(canonicalUri)
        if (query.isNotEmpty()) {
            sb.append('?')
            sb.append(
                query.entries
                    .map { percentEncode(it.key) to percentEncode(it.value) }
                    .sortedWith(compareBy({ it.first }, { it.second }))
                    .joinToString("&") { "${it.first}=${it.second}" }
            )
        }
        return URL(sb.toString())
    }

    private fun formatAmzDate(epochMilli: Long): String {
        val format = SimpleDateFormat("yyyyMMdd'T'HHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(epochMilli))
    }

    private companion object {
        const val META_SHA256_HEADER = "x-amz-meta-daytrace-sha256"
        const val STATUS_PRECONDITION_FAILED = 412
        const val LIST_PAGE_SIZE = 1000
    }
}
