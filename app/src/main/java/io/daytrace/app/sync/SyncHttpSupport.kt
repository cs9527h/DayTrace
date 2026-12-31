package io.daytrace.app.sync

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.ProtocolException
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
 * - 只用 [HttpURLConnection]，不引入新依赖，兼容 minSdk 26。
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
    val body: ByteArray
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.US)]?.firstOrNull()

    override fun toString(): String = "HttpSyncResult(status=$status, bodyBytes=${body.size})"
}

/** 重试与超时参数，两个网络适配器共用同一套语义。 */
internal data class HttpSyncPolicy(
    val connectTimeoutMs: Int = 10_000,
    val readTimeoutMs: Int = 30_000,
    val maxAttempts: Int = 4,
    val baseRetryDelayMs: Long = 500,
    val maxRetryDelayMs: Long = 30_000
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
            require(allowInsecureLocalhost && local) {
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

/** 去掉 ETag 的引号与弱校验前缀 W/，得到裸值；null/空返回 null。 */
internal fun normalizeEtag(raw: String?): String? {
    var value = raw?.trim() ?: return null
    if (value.startsWith("W/")) value = value.substring(2).trim()
    if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
        value = value.substring(1, value.length - 1)
    }
    return value.ifEmpty { null }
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
        // 以下特性在 Android 与 JVM 的实现上都应支持；个别实现不支持时逐项忽略，
        // 但 DOCTYPE 禁用失败则整体拒绝解析，避免 XXE 面。
        var doctypeDisabled = false
        try {
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            doctypeDisabled = true
        } catch (_: Exception) {
            // 继续尝试其他开关
        }
        if (!doctypeDisabled) {
            try {
                factory.setFeature("http://xml.org/sax/features/external-general-entities", false)
                factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            } catch (_: Exception) {
                throw SyncException.Integrity("$op: XML 解析器无法禁用外部实体，拒绝解析远端响应")
            }
        }
        return factory.newDocumentBuilder().parse(bytes.inputStream())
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

/**
 * 执行一次 HTTP 请求并完整读回响应体。
 *
 * - 不自动跟随重定向：3xx 交回上层分类（S3 的 301 意味着区域/端点配错，
 *   跟随会把签名与凭据带到未知主机）。
 * - 响应体按 Content-Length 校验完整性，提前结束视为 IO 失败（可重试）。
 * - PROPFIND/MKCOL/MOVE/PROPPATCH 等 WebDAV 方法：Android 的
 *   HttpURLConnection 接受任意大写方法名；桌面 JVM 只接受固定集合，
 *   此时回退到反射改 method 字段（JVM 单元测试需
 *   --add-opens java.base/java.net=ALL-UNNAMED；Android 上走不到这里）。
 */
internal fun httpSyncRequest(
    policy: HttpSyncPolicy,
    method: String,
    url: URL,
    headers: Map<String, String> = emptyMap(),
    body: ByteArray? = null
): HttpSyncResult {
    val connection = url.openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = policy.connectTimeoutMs
        connection.readTimeout = policy.readTimeoutMs
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        setRequestMethodCompat(connection, method)
        for ((name, value) in headers) {
            connection.setRequestProperty(name, value)
        }
        if (body != null) {
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
        }
        val status = connection.responseCode
        val responseHeaders = mutableMapOf<String, List<String>>()
        for ((name, values) in connection.headerFields) {
            if (name != null) responseHeaders[name.lowercase(Locale.US)] = values
        }
        val stream: InputStream? = try {
            if (status >= 400) connection.errorStream else connection.inputStream
        } catch (_: IOException) {
            connection.errorStream
        }
        val responseBody = if (method == "HEAD" || status == 204 || status == 304) {
            ByteArray(0)
        } else {
            stream?.use { readFully(it) } ?: ByteArray(0)
        }
        val declared = connection.getHeaderField("Content-Length")?.toLongOrNull()
        if (method != "HEAD" && declared != null && declared >= 0 &&
            responseBody.size.toLong() != declared
        ) {
            throw IOException(
                "响应体不完整: Content-Length=$declared 实际=${responseBody.size}"
            )
        }
        return HttpSyncResult(status, responseHeaders, responseBody)
    } finally {
        connection.disconnect()
    }
}

private fun readFully(stream: InputStream): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val read = stream.read(buffer)
        if (read < 0) break
        out.write(buffer, 0, read)
    }
    return out.toByteArray()
}

private fun setRequestMethodCompat(connection: HttpURLConnection, method: String) {
    try {
        connection.requestMethod = method
    } catch (e: ProtocolException) {
        // 桌面 JVM 回退路径（单元测试）；Android 不应走到这里。
        try {
            val field = HttpURLConnection::class.java.getDeclaredField("method")
            field.isAccessible = true
            field.set(connection, method)
        } catch (reflectionFailure: Exception) {
            throw SyncException.Permanent(
                "当前运行时不支持 HTTP 方法 $method（WebDAV 需要 PROPFIND 等方法）",
                reflectionFailure
            )
        }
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

/** 凭据脱敏展示：只保留首尾各 2 字符，短凭据全遮。 */
internal fun maskCredential(value: String?): String = when {
    value.isNullOrEmpty() -> "<empty>"
    value.length <= 6 -> "***"
    else -> value.take(2) + "***" + value.takeLast(2)
}
