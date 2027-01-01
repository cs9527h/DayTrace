package io.daytrace.app.sync

import java.io.IOException
import io.daytrace.app.BuildConfig
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 自建服务端适配器（第六阶段子任务 C）：对接仓库 `server/` 的 DayTrace
 * 同步服务，实现 [SyncAdapter] 不可变对象契约。
 *
 * - 仅用 [HttpURLConnection]，无新依赖；同步阻塞，调用方放后台线程。
 * - 能力声明如实对应服务端实现：条件写（If-Match / If-None-Match 原子
 *   判定）、强一致列举、原子写、Range 读、单对象上限默认 64 MiB
 *   （与服务端默认一致，可按部署配置传入；[checkServerCompatibility]
 *   会与服务端 /v1/meta 核对，不符时抛能力/永久失败，不静默降级）。
 * - 凭据脱敏：令牌只进 Authorization 头，永不写入日志（本类不打日志）、
 *   异常信息与 toString；异常只含状态码与服务端错误代码。
 * - 地址安全：默认只接受 HTTPS；明文 HTTP 仅限本机回环/模拟器宿主地址，
 *   仅调试包允许明文回环，保留旧参数仅为配置兼容。
 * - 撤销处理：令牌被撤销/过期时服务端返回 401，映射为
 *   [SyncException.Permanent]，引擎应暂停并提示重新登录登记设备，
 *   不做无意义重试；本地数据不受影响。
 */
class ServerSyncAdapter(
    baseUrl: String,
    private val token: String,
    val spaceId: String,
    val deviceId: String? = null,
    maxObjectBytes: Long = DEFAULT_MAX_OBJECT_BYTES,
    private val connectTimeoutMs: Int = 10_000,
    private val readTimeoutMs: Int = 60_000,
    private val allowInsecureHttp: Boolean = false
) : SyncAdapter {

    /** 规范化后的服务根地址（无尾斜杠），如 https://sync.example.com。 */
    val baseUrl: String = normalizeBaseUrl(baseUrl, allowInsecureHttp)

    override val capabilities: Capabilities = Capabilities(
        conditionalWrite = true,
        consistentList = true,
        atomicWrite = true,
        rangeRead = true,
        maxObjectBytes = maxObjectBytes
    )

    init {
        require(token.isNotBlank()) { "设备令牌不得为空" }
        require(SPACE_ID_REGEX.matches(spaceId)) { "空间 ID 格式非法" }
        require(connectTimeoutMs > 0 && readTimeoutMs > 0) { "超时必须为正数" }
    }

    override fun toString(): String =
        "ServerSyncAdapter(baseUrl=$baseUrl, spaceId=$spaceId, token=***)"

    // -- SyncAdapter 契约 ---------------------------------------------------

    override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
        validateSyncKey(key)
        requireSize(bytes)
        val resp = request(
            "PUT", objectPath(key), body = bytes,
            headers = mapOf("If-None-Match" to "*")
        )
        return when (resp.status) {
            200, 201 -> true
            412 -> false // 已存在：调用方须读回校验，不得当成功
            else -> throw mapError(resp, "putIfAbsent")
        }
    }

    override fun get(key: String): StoredObject? {
        validateSyncKey(key)
        val resp = request("GET", objectPath(key))
        return when (resp.status) {
            200 -> {
                val etag = resp.etag
                if (etag != null && sha256Hex(resp.body) != etag) {
                    throw SyncException.Integrity(
                        "远端对象校验和不符: key=$key（下载内容与 etag 不一致）"
                    )
                }
                StoredObject(key, resp.body, etag ?: sha256Hex(resp.body))
            }
            404 -> null
            else -> throw mapError(resp, "get")
        }
    }

    override fun head(key: String): ObjectMeta? {
        validateSyncKey(key)
        val resp = request("HEAD", objectPath(key))
        return when (resp.status) {
            200 -> ObjectMeta(
                key = key,
                sizeBytes = resp.contentLength,
                etag = resp.etag
            )
            404 -> null
            else -> throw mapError(resp, "head")
        }
    }

    override fun list(prefix: String): List<ObjectMeta> {
        val all = mutableListOf<ObjectMeta>()
        var cursor: String? = null
        while (true) {
            val page = listPage(prefix, cursor, LIST_PAGE_SIZE)
            all += page.metas
            cursor = page.nextCursor ?: break
        }
        return all
    }

    override fun listPage(prefix: String, cursor: String?, limit: Int): ListPage {
        require(limit > 0) { "limit 必须为正数" }
        validatePrefix(prefix)
        if (cursor != null) validateSyncKey(cursor)
        val query = StringBuilder("?limit=").append(limit)
        if (prefix.isNotEmpty()) query.append("&prefix=").append(encodeQuery(prefix))
        if (cursor != null) query.append("&cursor=").append(encodeQuery(cursor))
        val resp = request("GET", "/v1/spaces/$spaceId/objects$query")
        if (resp.status != 200) throw mapError(resp, "list")
        val root = MiniJson.parseObject(resp.bodyText(), "list 响应")
        val items = root["items"] as? List<*>
            ?: throw SyncException.Integrity("list 响应缺少 items")
        val metas = items.map { item ->
            val obj = item as? Map<*, *>
                ?: throw SyncException.Integrity("list 响应条目格式非法")
            ObjectMeta(
                key = obj["key"] as? String
                    ?: throw SyncException.Integrity("list 响应条目缺少 key"),
                sizeBytes = (obj["size"] as? Number)?.toLong()
                    ?: throw SyncException.Integrity("list 响应条目缺少 size"),
                etag = obj["etag"] as? String
            )
        }
        return ListPage(metas, root["nextCursor"] as? String)
    }

    override fun delete(key: String): Boolean {
        validateSyncKey(key)
        val resp = request("DELETE", objectPath(key))
        return when (resp.status) {
            200, 204 -> true
            404 -> false
            else -> throw mapError(resp, "delete")
        }
    }

    override fun putConditional(key: String, bytes: ByteArray, expectedEtag: String?): String? {
        validateSyncKey(key)
        requireSize(bytes)
        val headers = if (expectedEtag == null) {
            mapOf("If-None-Match" to "*")
        } else {
            require(ETAG_REGEX.matches(expectedEtag)) { "expectedEtag 格式非法" }
            mapOf("If-Match" to "\"$expectedEtag\"")
        }
        val resp = request("PUT", objectPath(key), body = bytes, headers = headers)
        return when (resp.status) {
            200, 201 -> {
                val newEtag = resp.etag ?: sha256Hex(bytes)
                if (newEtag != sha256Hex(bytes)) {
                    throw SyncException.Integrity(
                        "条件写返回 etag 与本地内容不符: key=$key"
                    )
                }
                newEtag
            }
            412 -> null // 条件不满足：远端已被并发修改，内容未被覆盖
            else -> throw mapError(resp, "putConditional")
        }
    }

    // -- 服务端专有操作 ------------------------------------------------------

    /**
     * 版本与能力兼容检查：拉 /v1/meta 核对 API 版本与能力声明。
     * 服务端过旧/过新抛 [SyncException.Permanent]，能力不足抛
     * [SyncException.Capability]；同步会话开始前应先调用。
     */
    fun checkServerCompatibility(): ServerMeta {
        val meta = fetchMeta(baseUrl, connectTimeoutMs, readTimeoutMs, allowInsecureHttp)
        if (meta.apiVersion < SUPPORTED_API_VERSION ||
            meta.minClientApiVersion > SUPPORTED_API_VERSION
        ) {
            throw SyncException.Permanent(
                "服务端 API 版本不兼容: server=${meta.apiVersion}" +
                    " minClient=${meta.minClientApiVersion}" +
                    " 本客户端支持=$SUPPORTED_API_VERSION，请升级服务端或应用"
            )
        }
        if (!meta.conditionalWrite || !meta.consistentList || !meta.atomicWrite) {
            throw SyncException.Capability(
                "服务端能力不足以支撑多设备写入:" +
                    " conditionalWrite=${meta.conditionalWrite}" +
                    " consistentList=${meta.consistentList}" +
                    " atomicWrite=${meta.atomicWrite}"
            )
        }
        if (meta.maxObjectBytes < capabilities.maxObjectBytes) {
            throw SyncException.Capability(
                "服务端单对象上限 ${meta.maxObjectBytes} 小于适配器声明" +
                    " ${capabilities.maxObjectBytes}，请按服务端配置构造适配器"
            )
        }
        return meta
    }

    /** 校验当前令牌与空间归属；令牌被撤销抛 Permanent，空间不存在/无权抛 Permanent。 */
    fun verifySession(): ServerSessionInfo {
        val resp = request("GET", "/v1/whoami")
        if (resp.status != 200) throw mapError(resp, "whoami")
        val root = MiniJson.parseObject(resp.bodyText(), "whoami 响应")
        val spaces = (root["spaces"] as? List<*>).orEmpty()
            .mapNotNull { (it as? Map<*, *>)?.get("spaceId") as? String }
        if (spaceId !in spaces) {
            throw SyncException.Permanent(
                "当前账号无权访问空间 $spaceId（不存在或已被移除）"
            )
        }
        return ServerSessionInfo(
            userId = root["userId"] as? String ?: "",
            username = root["username"] as? String ?: "",
            isAdmin = root["isAdmin"] as? Boolean ?: false,
            deviceId = root["deviceId"] as? String ?: deviceId,
            spaceIds = spaces
        )
    }

    /** 列举当前账号在服务端登记的设备（令牌状态，不含令牌本身）。 */
    fun listDevices(): List<ServerDevice> {
        val resp = request("GET", "/v1/devices")
        if (resp.status != 200) throw mapError(resp, "listDevices")
        val root = MiniJson.parseObject(resp.bodyText(), "listDevices 响应")
        return (root["devices"] as? List<*>).orEmpty().mapNotNull { item ->
            val obj = item as? Map<*, *> ?: return@mapNotNull null
            val id = obj["deviceId"] as? String ?: return@mapNotNull null
            ServerDevice(
                deviceId = id,
                name = obj["name"] as? String ?: "",
                revoked = obj["revoked"] as? Boolean ?: false,
                current = obj["current"] as? Boolean ?: false,
                lastSeenAt = obj["lastSeenAt"] as? String
            )
        }
    }

    /** 撤销当前设备令牌（登出）。撤销后本适配器所有请求都会 401。 */
    fun revokeCurrentDevice() {
        val resp = request("POST", "/v1/auth/logout", jsonBody = "{}")
        if (resp.status !in 200..299) throw mapError(resp, "logout")
    }

    // -- HTTP 基础 -----------------------------------------------------------

    private fun objectPath(key: String): String =
        "/v1/spaces/$spaceId/objects/" +
            key.split("/").joinToString("/") { encodePathSegment(it) }

    private fun requireSize(bytes: ByteArray) {
        if (bytes.size.toLong() > capabilities.maxObjectBytes) {
            throw SyncException.Permanent(
                "对象大小 ${bytes.size} 超过单对象上限 ${capabilities.maxObjectBytes}"
            )
        }
    }

    private fun validatePrefix(prefix: String) {
        if (prefix.isEmpty()) return
        val body = prefix.removeSuffix("/")
        require(body.isNotEmpty()) { "列举前缀非法: $prefix" }
        validateSyncKey(body)
    }

    private fun request(
        method: String,
        path: String,
        body: ByteArray? = null,
        jsonBody: String? = null,
        headers: Map<String, String> = emptyMap()
    ): Response = execute(
        baseUrl, method, path, token, body, jsonBody, headers,
        connectTimeoutMs, readTimeoutMs
    )

    private fun mapError(resp: Response, operation: String): SyncException =
        mapStatusError(resp, operation)

    companion object {
        /** 本客户端支持的服务端 API 版本。 */
        const val SUPPORTED_API_VERSION: Int = 1

        /** 与服务端默认配置一致的单对象上限（64 MiB）。 */
        const val DEFAULT_MAX_OBJECT_BYTES: Long = 64L * 1024 * 1024

        private const val LIST_PAGE_SIZE = 500
        private val SPACE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9\\-]{0,63}$")
        private val ETAG_REGEX = Regex("^[0-9a-f]{64}$")
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")

        /**
         * 登录并登记本设备，返回设备令牌会话。密码只用于本次请求，
         * 不保存、不记录；令牌由调用方存入安全存储（如 Keystore 加密偏好）。
         */
        fun login(
            baseUrl: String,
            username: String,
            password: String,
            deviceName: String,
            allowInsecureHttp: Boolean = false,
            connectTimeoutMs: Int = 10_000,
            readTimeoutMs: Int = 60_000
        ): ServerLogin {
            val normalized = normalizeBaseUrl(baseUrl, allowInsecureHttp)
            val payload = "{\"username\":${jsonString(username)}," +
                "\"password\":${jsonString(password)}," +
                "\"deviceName\":${jsonString(deviceName)}}"
            val resp = execute(
                normalized, "POST", "/v1/auth/login", token = null,
                jsonBody = payload,
                connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs
            )
            if (resp.status != 200) throw mapStatusError(resp, "login")
            val root = MiniJson.parseObject(resp.bodyText(), "login 响应")
            return ServerLogin(
                token = root["token"] as? String
                    ?: throw SyncException.Integrity("login 响应缺少 token"),
                deviceId = root["deviceId"] as? String
                    ?: throw SyncException.Integrity("login 响应缺少 deviceId"),
                userId = root["userId"] as? String ?: "",
                username = root["username"] as? String ?: username,
                isAdmin = root["isAdmin"] as? Boolean ?: false
            )
        }

        /** 用已登记令牌创建同步空间，返回空间 ID。 */
        fun createSpace(
            baseUrl: String,
            token: String,
            name: String,
            allowInsecureHttp: Boolean = false,
            connectTimeoutMs: Int = 10_000,
            readTimeoutMs: Int = 60_000
        ): ServerSpace {
            val normalized = normalizeBaseUrl(baseUrl, allowInsecureHttp)
            val resp = execute(
                normalized, "POST", "/v1/spaces", token = token,
                jsonBody = "{\"name\":${jsonString(name)}}",
                connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs
            )
            if (resp.status !in 200..299) throw mapStatusError(resp, "createSpace")
            val root = MiniJson.parseObject(resp.bodyText(), "createSpace 响应")
            return ServerSpace(
                spaceId = root["spaceId"] as? String
                    ?: throw SyncException.Integrity("createSpace 响应缺少 spaceId"),
                name = root["name"] as? String ?: name
            )
        }

        /** 列举当前账号可访问的空间。 */
        fun listSpaces(
            baseUrl: String,
            token: String,
            allowInsecureHttp: Boolean = false,
            connectTimeoutMs: Int = 10_000,
            readTimeoutMs: Int = 60_000
        ): List<ServerSpace> {
            val normalized = normalizeBaseUrl(baseUrl, allowInsecureHttp)
            val resp = execute(
                normalized, "GET", "/v1/spaces", token = token,
                connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs
            )
            if (resp.status != 200) throw mapStatusError(resp, "listSpaces")
            val root = MiniJson.parseObject(resp.bodyText(), "listSpaces 响应")
            return (root["spaces"] as? List<*>).orEmpty().mapNotNull { item ->
                val obj = item as? Map<*, *> ?: return@mapNotNull null
                val id = obj["spaceId"] as? String ?: return@mapNotNull null
                ServerSpace(
                    spaceId = id,
                    name = obj["name"] as? String ?: "",
                    usedBytes = (obj["usedBytes"] as? Number)?.toLong() ?: 0,
                    objectCount = (obj["objectCount"] as? Number)?.toLong() ?: 0,
                    quotaBytes = (obj["quotaBytes"] as? Number)?.toLong() ?: 0
                )
            }
        }

        /** 撤销指定设备（自己的设备，或管理员撤销任意设备）。 */
        fun revokeDevice(
            baseUrl: String,
            token: String,
            deviceId: String,
            allowInsecureHttp: Boolean = false,
            connectTimeoutMs: Int = 10_000,
            readTimeoutMs: Int = 60_000
        ) {
            require(SPACE_ID_REGEX.matches(deviceId)) { "设备 ID 格式非法" }
            val normalized = normalizeBaseUrl(baseUrl, allowInsecureHttp)
            val resp = execute(
                normalized, "DELETE", "/v1/devices/$deviceId", token = token,
                connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs
            )
            if (resp.status !in 200..299) throw mapStatusError(resp, "revokeDevice")
        }

        /** 仅拉取服务端元信息做兼容预检（不需令牌）。 */
        fun fetchMeta(
            baseUrl: String,
            connectTimeoutMs: Int = 10_000,
            readTimeoutMs: Int = 60_000,
            allowInsecureHttp: Boolean = false
        ): ServerMeta {
            val normalized = normalizeBaseUrl(baseUrl, allowInsecureHttp)
            val resp = execute(
                normalized, "GET", "/v1/meta", token = null,
                connectTimeoutMs = connectTimeoutMs, readTimeoutMs = readTimeoutMs
            )
            if (resp.status != 200) throw mapStatusError(resp, "meta")
            val root = MiniJson.parseObject(resp.bodyText(), "meta 响应")
            val caps = root["capabilities"] as? Map<*, *> ?: emptyMap<Any, Any>()
            return ServerMeta(
                serverVersion = root["serverVersion"] as? String ?: "",
                apiVersion = (root["apiVersion"] as? Number)?.toInt() ?: 0,
                minClientApiVersion =
                    (root["minClientApiVersion"] as? Number)?.toInt() ?: 0,
                conditionalWrite = caps["conditionalWrite"] as? Boolean ?: false,
                consistentList = caps["consistentList"] as? Boolean ?: false,
                atomicWrite = caps["atomicWrite"] as? Boolean ?: false,
                rangeRead = caps["rangeRead"] as? Boolean ?: false,
                maxObjectBytes = (caps["maxObjectBytes"] as? Number)?.toLong() ?: 0
            )
        }

        internal fun normalizeBaseUrl(raw: String, allowInsecureHttp: Boolean): String {
            val trimmed = raw.trim().trimEnd('/')
            require(trimmed.isNotEmpty()) { "服务地址不得为空" }
            val url = try {
                URL(trimmed)
            } catch (e: Exception) {
                throw IllegalArgumentException("服务地址非法: 无法解析", e)
            }
            require(url.userInfo == null) { "服务地址不得内嵌账号密码" }
            require(url.query == null && url.ref == null) {
                "服务地址不得带查询串或片段"
            }
            when (url.protocol.lowercase()) {
                "https" -> Unit
                "http" -> require(BuildConfig.DEBUG && url.host in LOOPBACK_HOSTS) {
                    "仅调试包可访问回环 HTTP，其他地址请使用 HTTPS"
                }
                else -> throw IllegalArgumentException("服务地址协议仅支持 https/http")
            }
            return trimmed
        }
    }
}

/** 登录登记结果；[token] 只应存入安全存储，禁止记录日志。 */
data class ServerLogin(
    val token: String,
    val deviceId: String,
    val userId: String,
    val username: String,
    val isAdmin: Boolean
) {
    override fun toString(): String =
        "ServerLogin(username=$username, deviceId=$deviceId, token=***)"
}

/** 服务端空间摘要。 */
data class ServerSpace(
    val spaceId: String,
    val name: String,
    val usedBytes: Long = 0,
    val objectCount: Long = 0,
    val quotaBytes: Long = 0
)

/** 服务端登记设备摘要（不含令牌）。 */
data class ServerDevice(
    val deviceId: String,
    val name: String,
    val revoked: Boolean,
    val current: Boolean,
    val lastSeenAt: String? = null
)

/** 当前令牌会话信息（whoami）。 */
data class ServerSessionInfo(
    val userId: String,
    val username: String,
    val isAdmin: Boolean,
    val deviceId: String?,
    val spaceIds: List<String>
)

/** 服务端 /v1/meta 声明。 */
data class ServerMeta(
    val serverVersion: String,
    val apiVersion: Int,
    val minClientApiVersion: Int,
    val conditionalWrite: Boolean,
    val consistentList: Boolean,
    val atomicWrite: Boolean,
    val rangeRead: Boolean,
    val maxObjectBytes: Long
)

// ---------------------------------------------------------------------------
// HTTP 执行与错误映射（文件内私有，不暴露令牌到任何字符串）
// ---------------------------------------------------------------------------

private class Response(
    val status: Int,
    val body: ByteArray,
    val etag: String?,
    val contentLength: Long
) {
    fun bodyText(): String = body.toString(Charsets.UTF_8)

    /** 服务端错误代码（{"error":"..."}），解析失败返回 null。 */
    fun errorCode(): String? = try {
        MiniJson.parseObject(bodyText(), "错误响应")["error"] as? String
    } catch (_: Exception) {
        null
    }
}

private fun execute(
    baseUrl: String,
    method: String,
    path: String,
    token: String?,
    body: ByteArray? = null,
    jsonBody: String? = null,
    headers: Map<String, String> = emptyMap(),
    connectTimeoutMs: Int,
    readTimeoutMs: Int
): Response {
    val connection = try {
        URL(baseUrl + path).openConnection() as HttpURLConnection
    } catch (e: IOException) {
        throw SyncException.Transient("连接同步服务端失败（$method）", e)
    }
    try {
        connection.requestMethod = method
        connection.connectTimeout = connectTimeoutMs
        connection.readTimeout = readTimeoutMs
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.setRequestProperty("Accept", "application/json")
        connection.setRequestProperty("User-Agent", "DayTrace-Android")
        if (token != null) {
            connection.setRequestProperty("Authorization", "Bearer $token")
        }
        headers.forEach { (k, v) -> connection.setRequestProperty(k, v) }
        val payload = body ?: jsonBody?.toByteArray(Charsets.UTF_8)
        if (payload != null) {
            connection.doOutput = true
            connection.setRequestProperty(
                "Content-Type",
                if (jsonBody != null) "application/json; charset=utf-8"
                else "application/octet-stream"
            )
            if (payload.isEmpty()) {
                connection.setRequestProperty("Content-Length", "0")
            } else {
                connection.setFixedLengthStreamingMode(payload.size)
            }
            connection.outputStream.use { it.write(payload) }
        }
        val status = connection.responseCode
        val stream = if (status in 200..299) connection.inputStream
        else connection.errorStream
        val responseBody = if (method == "HEAD" || stream == null) {
            ByteArray(0)
        } else {
            stream.use { input ->
                val limit = if (status !in 200..299) 64 * 1024
                    else if (method == "GET" && "/objects/" in path) 64 * 1024 * 1024
                    else 2 * 1024 * 1024
                fun oversized(): Nothing = throw SyncException.Permanent("服务端响应超过安全限制")
                val length = connection.contentLengthLong
                if (length > limit) oversized()
                if (length >= 0) {
                    val bytes = ByteArray(length.toInt())
                    java.io.DataInputStream(input).readFully(bytes)
                    if (input.read() != -1) oversized()
                    bytes
                } else {
                    val output = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val n = input.read(buffer)
                        if (n == -1) break
                        if (n > limit - output.size()) oversized()
                        output.write(buffer, 0, n)
                    }
                    output.toByteArray()
                }
            }
        }
        return Response(
            status = status,
            body = responseBody,
            etag = parseEtag(connection.getHeaderField("ETag")),
            contentLength = connection.getHeaderField("Content-Length")
                ?.toLongOrNull() ?: responseBody.size.toLong()
        )
    } catch (e: SyncException) {
        throw e
    } catch (e: IOException) {
        // 网络抖动/超时：瞬时失败，队列保留退避重试。信息不含地址与令牌。
        throw SyncException.Transient("同步服务端请求失败（$method）: ${e.javaClass.simpleName}", e)
    } finally {
        connection.disconnect()
    }
}

private fun mapStatusError(resp: Response, operation: String): SyncException {
    val code = resp.errorCode()
    val detail = "服务端返回 ${resp.status}" + (code?.let { "（$it）" } ?: "") +
        "，操作=$operation"
    return when (resp.status) {
        401, 403 -> SyncException.Permanent(
            "设备令牌无效、已撤销或无权限，请重新登录登记设备；$detail"
        )
        404 -> SyncException.Permanent("空间或对象不存在（或无权访问）；$detail")
        413 -> SyncException.Permanent("对象超过服务端单对象上限；$detail")
        507 -> SyncException.Permanent("同步空间配额已满；$detail")
        429 -> SyncException.Transient("服务端限流，稍后重试；$detail")
        in 500..599 -> SyncException.Transient("服务端暂时不可用；$detail")
        in 300..399 -> SyncException.Permanent(
            "服务端返回重定向，请把服务地址改成最终 HTTPS 地址；$detail"
        )
        else -> SyncException.Permanent("请求被服务端拒绝；$detail")
    }
}

private fun parseEtag(header: String?): String? {
    if (header == null) return null
    var value = header.trim()
    if (value.startsWith("W/")) value = value.substring(2).trim()
    if (value.length >= 2 && value.first() == '"' && value.last() == '"') {
        value = value.substring(1, value.length - 1)
    }
    return value.ifEmpty { null }
}

private fun encodePathSegment(segment: String): String {
    val sb = StringBuilder()
    for (byte in segment.toByteArray(Charsets.UTF_8)) {
        val c = byte.toInt().toChar()
        if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
            c == '-' || c == '.' || c == '_' || c == '~'
        ) {
            sb.append(c)
        } else {
            sb.append('%').append(String.format("%02X", byte.toInt() and 0xFF))
        }
    }
    return sb.toString()
}

private fun encodeQuery(value: String): String =
    URLEncoder.encode(value, "UTF-8").replace("+", "%20")

private fun jsonString(value: String): String {
    val sb = StringBuilder("\"")
    for (c in value) {
        when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c.code < 0x20) sb.append(String.format("\\u%04x", c.code))
            else sb.append(c)
        }
    }
    return sb.append('"').toString()
}

/**
 * 极简 JSON 解析器（对象/数组/字符串/数字/布尔/null），仅供解析本服务端
 * 响应；避免依赖 Android org.json（JVM 单元测试下为 stub）。
 * 解析失败抛 [SyncException.Integrity]，不回显响应内容。
 */
internal object MiniJson {
    fun parseObject(text: String, what: String): Map<String, Any?> {
        val value = Parser(text, what).parseValue()
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?>
            ?: throw SyncException.Integrity("$what 不是 JSON 对象")
    }

    private class Parser(private val text: String, private val what: String) {
        private var pos = 0

        fun parseValue(): Any? {
            skipWhitespace()
            val value = readValue()
            skipWhitespace()
            if (pos != text.length) fail()
            return value
        }

        private fun fail(): Nothing =
            throw SyncException.Integrity("$what 解析失败（位置 $pos）")

        private fun skipWhitespace() {
            while (pos < text.length && text[pos] in " \t\r\n") pos++
        }

        private fun peek(): Char = if (pos < text.length) text[pos] else fail()

        private fun readValue(): Any? = when (peek()) {
            '{' -> readObject()
            '[' -> readArray()
            '"' -> readString()
            't' -> readLiteral("true", true)
            'f' -> readLiteral("false", false)
            'n' -> readLiteral("null", null)
            else -> readNumber()
        }

        private fun readObject(): Map<String, Any?> {
            pos++ // {
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                val key = readString()
                skipWhitespace()
                if (peek() != ':') fail()
                pos++
                skipWhitespace()
                map[key] = readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> fail()
                }
            }
        }

        private fun readArray(): List<Any?> {
            pos++ // [
            val list = mutableListOf<Any?>()
            skipWhitespace()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                skipWhitespace()
                list += readValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> fail()
                }
            }
        }

        private fun readString(): String {
            if (peek() != '"') fail()
            pos++
            val sb = StringBuilder()
            while (true) {
                if (pos >= text.length) fail()
                when (val c = text[pos++]) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (pos >= text.length) fail()
                        when (val esc = text[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > text.length) fail()
                                val hex = text.substring(pos, pos + 4)
                                pos += 4
                                sb.append(
                                    hex.toIntOrNull(16)?.toChar() ?: fail()
                                )
                            }
                            else -> fail()
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun readLiteral(literal: String, value: Any?): Any? {
            if (!text.startsWith(literal, pos)) fail()
            pos += literal.length
            return value
        }

        private fun readNumber(): Number {
            val start = pos
            if (pos < text.length && text[pos] == '-') pos++
            while (pos < text.length && text[pos] in "0123456789.eE+-") pos++
            val raw = text.substring(start, pos)
            return raw.toLongOrNull() ?: raw.toDoubleOrNull() ?: fail()
        }
    }
}
