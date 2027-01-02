package io.daytrace.app.sync

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.StringReader
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * S3 / WebDAV 网络适配器共享的 HTTP 基础设施（内部实现，不对外暴露）。
 *
 * 约束：
 * - 复用 OkHttp，使用 WebDAV 原生方法，兼容 minSdk 26。
 * - 凭据只出现在请求头里，绝不写入异常信息与日志；异常只含操作名、
 *   HTTP 状态与服务端错误码。
 * - 强制 HTTPS；明文 http 仅在调用方显式打开 allowInsecureLocalhost
 *   且主机为 localhost / 127.0.0.1 / ::1 时允许（本地 mock 测试专用，
 *   生产配置打开它也无法连到远程明文服务）。
 * - 重试只针对瞬时失败（429 / 5xx / 锁定冲突 / IO 异常），指数退避并
 *   尊重 Retry-After；条件写请求重试是安全的（If-None-Match / If-Match
 *   保证重复执行不会覆盖他人数据，响应丢失由上层读回校验收敛）。
 */

/** 一次 HTTP 请求的完整结果。响应头键统一小写。 */
internal class HttpSyncResult(
    val status: Int,
    val headers: Map<String, List<String>>,
    val body: ByteArray,
    val stream: java.io.InputStream? = null
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.US)]?.firstOrNull()

    override fun toString(): String = "HttpSyncResult(status=$status, bodyBytes=${body.size})"
}

/** 重试与超时参数，两个网络适配器共用同一套语义。 */
internal data class HttpSyncPolicy(
    val connectTimeoutMs: Int = 8_000,
    val readTimeoutMs: Int = 25_000,
    val maxAttempts: Int = 3,
    val baseRetryDelayMs: Long = 500,
    val maxRetryDelayMs: Long = 8_000
) {
    init {
        require(connectTimeoutMs > 0) { "connectTimeoutMs 必须为正数" }
        require(readTimeoutMs > 0) { "readTimeoutMs 必须为正数" }
        require(maxAttempts in 1..8) { "maxAttempts 必须在 1..8" }
        require(baseRetryDelayMs >= 0) { "baseRetryDelayMs 不得为负" }
        require(maxRetryDelayMs >= baseRetryDelayMs) { "maxRetryDelayMs 不得小于 baseRetryDelayMs" }
    }
}

/** 校验端点 URL：必须 https；http 仅限显式允许的 localhost 测试。返回解析后的 URL。 */
internal fun requireSecureEndpoint(raw: String, allowInsecureLocalhost: Boolean, label: String): URL {
    val url = try {
        URL(raw.trim())
    } catch (e: Exception) {
        throw IllegalArgumentException("$label 不是合法 URL", e)
    }
    require(url.host.isNotEmpty()) { "$label 缺少主机名" }
    require(url.userInfo == null) { "$label 不得内嵌用户名/密码，请用配置字段传凭据" }
    require(url.query == null && url.ref == null) { "$label 不得带查询串或片段" }
    when (url.protocol.lowercase(Locale.US)) {
        "https" -> Unit
        "http" -> {
            val host = url.host.lowercase(Locale.US)
            val local = host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "[::1]"
            require(io.daytrace.app.BuildConfig.DEBUG && allowInsecureLocalhost && local) {
                "$label 必须使用 HTTPS；明文 http 仅在 allowInsecureLocalhost=true" +
                    " 且主机为 localhost 时允许（本地测试专用）"
            }
        }
        else -> throw IllegalArgumentException("$label 协议必须是 https（当前 ${url.protocol}）")
    }
    return url
}

/** 规范化配置前缀：去掉首尾斜杠，逐段校验，空前缀返回空串。 */
internal fun normalizeSyncPrefix(prefix: String): String {
    val trimmed = prefix.trim().trim('/')
    if (trimmed.isEmpty()) return ""
    require('\\' !in trimmed) { "prefix 不得含反斜杠" }
    for (segment in trimmed.split("/")) {
        require(segment.isNotEmpty() && segment != "." && segment != "..") {
            "prefix 路径段非法"
        }
    }
    return trimmed
}

/** 把逻辑键拼到配置前缀下，得到远端完整键。 */
internal fun prefixedKey(prefix: String, key: String): String =
    if (prefix.isEmpty()) key else "$prefix/$key"

/** 从远端完整键剥掉配置前缀；不属于本前缀返回 null。 */
internal fun stripSyncPrefix(prefix: String, remoteKey: String): String? = when {
    prefix.isEmpty() -> remoteKey
    remoteKey.startsWith("$prefix/") -> remoteKey.removePrefix("$prefix/")
    else -> null
}

private val UNRESERVED: Set<Char> =
    (('A'..'Z') + ('a'..'z') + ('0'..'9') + listOf('-', '_', '.', '~')).toSet()

/** RFC 3986 百分号编码（UTF-8，大写十六进制）；[keepSlash] 时保留路径分隔符。 */
internal fun percentEncode(value: String, keepSlash: Boolean = false): String {
    val sb = StringBuilder()
    for (byte in value.toByteArray(StandardCharsets.UTF_8)) {
        val c = byte.toInt().toChar()
        if (c in UNRESERVED || (keepSlash && c == '/')) {
            sb.append(c)
        } else {
            sb.append('%').append("%02X".format(byte.toInt() and 0xFF))
        }
    }
    return sb.toString()
}

/** 百分号解码（UTF-8）；非法序列原样保留，不抛异常。加号不转空格（路径语义）。 */
internal fun percentDecode(value: String): String {
    if ('%' !in value) return value
    val out = ByteArrayOutputStream()
    var i = 0
    while (i < value.length) {
        val c = value[i]
        if (c == '%' && i + 2 < value.length) {
            val hex = value.substring(i + 1, i + 3).toIntOrNull(16)
            if (hex != null) {
                out.write(hex)
                i += 3
                continue
            }
        }
        out.write(c.toString().toByteArray(StandardCharsets.UTF_8))
        i++
    }
    return String(out.toByteArray(), StandardCharsets.UTF_8)
}

/** 只接受强 ETag，弱校验不能升级后用于 If-Match；null/空返回 null。 */
internal fun normalizeEtag(raw: String?): String? {
    var value = raw?.trim() ?: return null
    if (value.startsWith("W/")) return null
    if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
        value = value.substring(1, value.length - 1)
    }
    return value.takeIf { it.isNotEmpty() && it != "*" && it.none { c -> c <= ' ' || c == '"' } }
}

/** 把裸 ETag 包成强校验形式 `"..."` 用于 If-Match；已带引号则原样。 */
internal fun quotedEtag(raw: String): String {
    val value = raw.trim()
    return if (value.startsWith("\"") || value.startsWith("W/")) value else "\"$value\""
}

/** 解析 HTTP 日期（RFC 1123）为 epoch 毫秒；失败返回 null。 */
internal fun parseHttpDate(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    val format = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
    format.timeZone = TimeZone.getTimeZone("GMT")
    return try {
        format.parse(raw.trim())?.time
    } catch (_: Exception) {
        null
    }
}

/** 解析 S3 ListObjectsV2 的 ISO-8601 LastModified；失败返回 null。 */
internal fun parseIso8601(raw: String?): Long? {
    if (raw.isNullOrBlank()) return null
    val patterns = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX"
    )
    for (pattern in patterns) {
        val format = SimpleDateFormat(pattern, Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        try {
            return format.parse(raw.trim())?.time
        } catch (_: Exception) {
            // 试下一个格式
        }
    }
    return null
}

/**
 * 安全解析 XML：禁用 DOCTYPE 与外部实体（防 XXE），命名空间感知。
 * 解析失败抛 [SyncException.Integrity]（远端返回了不可理解的内容）。
 */
internal fun parseXmlSecure(bytes: ByteArray, op: String): Document {
    try {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        factory.isExpandEntityReferences = false
        // Android 的解析器未实现桌面 Xerces 特性。限定 UTF-8，无编码二次
        // 解释，进入 DOM 前拒绝所有实体/DTD 声明。解析器也不能访问外部资源。
        if (bytes.size > 4 * 1024 * 1024) throw SyncException.Integrity("$op: XML 过大")
        val text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        if ('\u0000' in text || "<!DOCTYPE" in text || "<!ENTITY" in text)
            throw SyncException.Integrity("$op: XML 含不支持的声明")
        val builder = factory.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> throw SAXException("External references denied") }
        return builder.parse(InputSource(StringReader(text)))
    } catch (e: SyncException) {
        throw e
    } catch (e: Exception) {
        throw SyncException.Integrity("$op: 远端 XML 响应无法解析", e)
    }
}

/** 按本地名（忽略命名空间前缀）取直接子元素文本。 */
internal fun Element.childText(localName: String): String? {
    val children = childNodes
    for (i in 0 until children.length) {
        val node = children.item(i)
        if (node.nodeType == Node.ELEMENT_NODE && node.localName == localName) {
            return node.textContent
        }
    }
    return null
}

/** 按本地名取全部直接子元素。 */
internal fun Element.childElements(localName: String): List<Element> {
    val result = mutableListOf<Element>()
    val children = childNodes
    for (i in 0 until children.length) {
        val node = children.item(i)
        if (node.nodeType == Node.ELEMENT_NODE && node.localName == localName) {
            result += node as Element
        }
    }
    return result
}

/** XML 文本转义（生成请求体用）。 */
internal fun xmlEscape(value: String): String = value
    .replace("&", "&amp;")
    .replace("<", "&lt;")
    .replace(">", "&gt;")
    .replace("\"", "&quot;")
    .replace("'", "&apos;")

// Shared connections, no transparent redirects or retries beyond the adapter policy.
private val client by lazy {
    OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).build()
}

internal val maxBufferedObjectBytes: Long
    get() = minOf(64L * 1024 * 1024, Runtime.getRuntime().maxMemory() / 6)

internal fun httpSyncRequest(
    policy: HttpSyncPolicy,
    method: String,
    url: URL,
    headers: Map<String, String> = emptyMap(),
    body: ByteArray? = null
): HttpSyncResult = httpSyncTransfer(policy, method, url, headers, body?.toRequestBody())

/** Only callers requesting a 200 download stream take ownership of the response.
 * Status/error bodies remain bounded, including redirects and token refreshes. */
internal fun httpSyncTransfer(
    policy: HttpSyncPolicy, method: String, url: URL, headers: Map<String, String>,
    body: okhttp3.RequestBody?, streamResponse: Boolean = false
): HttpSyncResult {
    val transport = client.newBuilder()
        .connectTimeout(policy.connectTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(policy.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .writeTimeout(policy.readTimeoutMs.toLong(), TimeUnit.MILLISECONDS)
        .build()
    val payload = body ?: if (method == "POST" || method == "PUT") ByteArray(0).toRequestBody() else null
    val builder = Request.Builder().url(url).header("Accept-Encoding", "identity")
    for ((name, value) in headers) builder.header(name, value)
    val request = builder.method(method, payload).build()
    val received = transport.newCall(request).execute()
    if (streamResponse && received.code == 200 && received.body != null) {
        return HttpSyncResult(200, received.headers.toMultimap(), ByteArray(0),
            checkNotNull(received.body).byteStream())
    }
    received.use { response ->
        val status = response.code
        val limit = if (status >= 300) 1024L * 1024 else maxBufferedObjectBytes
        val declared = response.header("Content-Length")?.toLongOrNull()
        val bytes = if (method == "HEAD" || status == 204 || status == 304) {
            ByteArray(0)
        } else {
            if (declared != null && declared > limit)
                throw SyncException.Capability("响应体超过内存安全上限")
            val stream = response.body?.source()
            if (stream != null && stream.request(limit + 1))
                throw SyncException.Capability("响应体超过内存安全上限")
            stream?.readByteArray() ?: ByteArray(0)
        }
        if (method != "HEAD" && declared != null && declared >= 0 && bytes.size.toLong() != declared)
            throw IOException("响应体不完整")
        return HttpSyncResult(status, response.headers.toMultimap(), bytes)
    }
}

/** 默认可重试状态：限流、网关/服务瞬时错误、WebDAV 锁定。 */
internal val RETRYABLE_STATUSES: Set<Int> = setOf(408, 423, 429, 500, 502, 503, 504)

/**
 * 带退避重试地执行请求。每次尝试都重新调用 [attempt]（签名含时间戳，
 * 必须重签）。返回第一个不可重试的结果；重试耗尽后：
 * - 最后是 HTTP 结果：原样返回，由上层按状态分类；
 * - 最后是 IO 异常：抛 [SyncException.Transient]。
 *
 * [extraRetryable] 允许渠道追加状态（如 S3 条件写冲突 409）。
 * [sleeper] 可注入以便测试不真实等待。
 */
internal fun httpSyncWithRetry(
    policy: HttpSyncPolicy,
    op: String,
    sleeper: (Long) -> Unit,
    extraRetryable: Set<Int> = emptySet(),
    attempt: () -> HttpSyncResult
): HttpSyncResult {
    var lastIoFailure: IOException? = null
    for (index in 0 until policy.maxAttempts) {
        val result = try {
            attempt()
        } catch (e: javax.net.ssl.SSLException) {
            throw SyncException.Permanent("$op: TLS 验证失败")
        } catch (e: IOException) {
            lastIoFailure = e
            null
        }
        if (result != null) {
            val retryable = result.status in RETRYABLE_STATUSES || result.status in extraRetryable
            if (!retryable || index == policy.maxAttempts - 1) return result
            sleepBeforeRetry(policy, sleeper, index, result.header("retry-after"))
        } else {
            if (index == policy.maxAttempts - 1) break
            sleepBeforeRetry(policy, sleeper, index, null)
        }
    }
    throw SyncException.Transient(
        "$op: 网络请求在 ${policy.maxAttempts} 次尝试后仍失败",
        lastIoFailure
    )
}

private fun sleepBeforeRetry(
    policy: HttpSyncPolicy,
    sleeper: (Long) -> Unit,
    attemptIndex: Int,
    retryAfterHeader: String?
) {
    val exponential = policy.baseRetryDelayMs shl attemptIndex.coerceAtMost(10)
    val retryAfterMs = retryAfterHeader?.trim()?.toLongOrNull()?.let { it * 1000 }
    val delay = minOf(policy.maxRetryDelayMs, maxOf(exponential, retryAfterMs ?: 0L))
    if (delay > 0) sleeper(delay)
}

/**
 * 把 HTTP 状态分类为同步异常（调用方已单独处理 2xx 与条件冲突 412 等
 * 业务状态后调用）。凭据失效（401/403）、配额/大小（413/507）、
 * 端点配错（3xx）为永久失败；限流与 5xx 在重试耗尽后为瞬时失败。
 * [serverCode] 只放服务端错误码字符串，不放响应体原文。
 */
internal fun httpStatusException(
    op: String,
    status: Int,
    serverCode: String? = null
): SyncException {
    val detail = if (serverCode.isNullOrBlank()) "" else " code=$serverCode"
    return when {
        status == 401 || status == 403 -> SyncException.Permanent(
            "$op: 凭据被拒绝或权限不足 (HTTP $status$detail)，请检查凭据与桶/目录权限"
        )
        status == 429 || status in 500..599 || status == 408 || status == 423 ->
            SyncException.Transient("$op: 服务端瞬时失败 (HTTP $status$detail)，已退避重试")
        status in 300..399 -> SyncException.Permanent(
            "$op: 服务端重定向 (HTTP $status$detail)，端点或区域配置可能不正确"
        )
        else -> SyncException.Permanent("$op: 请求被拒绝 (HTTP $status$detail)")
    }
}

/**
 * 索引类小对象的条件 GET 缓存（S3/WebDAV 共用）：只缓存
 * meta/space.sync、index/head.sync 与检查点对象，凭服务端
 * ETag（优先）或 Last-Modified 发 If-None-Match /
 * If-Modified-Since，服务端回 304 才复用缓存字节；200 用新
 * 字节替换，404/写入/删除即失效，网络与权限错误绝不拿旧
 * 数据兜底（调用方只在拿到 304 时读缓存）。缓存活在进程内
 * 并按配置身份分桶，适配器每轮重建也能复用；身份变化（换
 * 账号/桶/目录）自动落到另一桶，不串数据。即使身份相同而
 * 远端已换内容，条件请求也会由服务端判定回 200，不会误用。
 */
internal class ConditionalObjectCache {

    internal class Entry(
        val etag: String?,
        val lastModified: String?,
        val bytes: ByteArray
    )

    private val entries = LinkedHashMap<String, Entry>()

    @Synchronized
    fun get(key: String): Entry? = entries[key]

    @Synchronized
    fun put(key: String, etag: String?, lastModified: String?, bytes: ByteArray) {
        if (!isCacheableKey(key) || bytes.size > MAX_ENTRY_BYTES) {
            entries.remove(key)
            return
        }
        if (etag.isNullOrBlank() && lastModified.isNullOrBlank()) {
            entries.remove(key)
            return
        }
        entries.remove(key)
        entries[key] = Entry(etag, lastModified, bytes.copyOf())
        while (entries.size > MAX_ENTRIES) {
            entries.remove(entries.keys.first())
        }
    }

    @Synchronized
    fun invalidate(key: String) {
        entries.remove(key)
    }

    /** 条件请求头：有 ETag 只发 If-None-Match（RFC 规定此时忽略时间条件）。 */
    fun conditionalHeaders(entry: Entry): Map<String, String> = when {
        !entry.etag.isNullOrBlank() -> mapOf("If-None-Match" to entry.etag)
        !entry.lastModified.isNullOrBlank() ->
            mapOf("If-Modified-Since" to entry.lastModified)
        else -> emptyMap()
    }

    companion object {
        private const val MAX_ENTRIES = 8
        private const val MAX_ENTRY_BYTES = 4 * 1024 * 1024

        /** 只缓存每轮必读的小对象；附件/变更本体不进缓存防内存膨胀。 */
        fun isCacheableKey(key: String): Boolean =
            key == "meta/space.sync" || key == "index/head.sync" ||
                (key.startsWith("index/checkpoint-") && key.endsWith(".sync"))

        private val byIdentity =
            java.util.concurrent.ConcurrentHashMap<String, ConditionalObjectCache>()

        /** 按配置身份取进程内缓存桶；桶数有界，防反复改配置涨内存。 */
        fun forIdentity(identity: String): ConditionalObjectCache {
            if (byIdentity.size > 16 && !byIdentity.containsKey(identity)) {
                byIdentity.clear()
            }
            return byIdentity.getOrPut(identity) { ConditionalObjectCache() }
        }
    }
}

/** 凭据脱敏展示：只保留首尾各 2 字符，短凭据全遮。 */
internal fun maskCredential(value: String?): String = when {
    value.isNullOrEmpty() -> "<empty>"
    value.length <= 6 -> "***"
    else -> value.take(2) + "***" + value.takeLast(2)
}
