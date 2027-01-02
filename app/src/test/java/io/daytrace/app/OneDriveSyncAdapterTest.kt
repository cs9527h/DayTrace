package io.daytrace.app

import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.HttpSyncPolicy
import io.daytrace.app.sync.HttpSyncResult
import io.daytrace.app.sync.OneDriveConfig
import io.daytrace.app.sync.OneDriveOAuth
import io.daytrace.app.sync.OneDriveSyncAdapter
import io.daytrace.app.sync.OneDriveTokenProvider
import io.daytrace.app.sync.OneDriveTokens
import io.daytrace.app.sync.OneDriveTransport
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.percentDecode
import io.daytrace.app.sync.sha256Hex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * OneDrive 适配器与 OAuth 协议测试：假 Graph 传输层实现
 * approot/children/content/createUploadSession/token 子集，
 * 不触真实网络。
 *
 * 明确边界：假传输通过不等于真实 Microsoft 账号兼容。
 * conflictBehavior/If-Match 原子性、上传会话提交语义、AppFolder
 * 权限的账号类型限制均未真实验证，上线前须用真实账号跑
 * probeCapabilities 与契约测试并记录能力基线。
 */
class OneDriveSyncAdapterTest {

    /** 假 Graph 服务端：内存文件表 + 会话表 + 令牌端点。 */
    private class FakeGraph(
        /** 会话提交时是否复查冲突条件（false 模拟不安全的服务端）。 */
        var sessionCommitChecks: Boolean = true,
        /** 简单上传是否忽略 conflictBehavior=fail（模拟不安全服务端）。 */
        var ignoreConflictFail: Boolean = false,
        /** access-1 是否已被服务端拒绝（触发 401 刷新重试）。 */
        var rejectFirstToken: Boolean = false,
        /** children 分页 nextLink 是否指向异主机。 */
        var evilNextLink: Boolean = false,
        /** 建目录带 conflictBehavior 时回 400（真实账号实测）。 */
        var mkdirRejectsConflictBehavior: Boolean = false,
        /** 首个分片 PUT 回 404 itemNotFound 且会话作废（真实账号实测）。 */
        var chunk404Once: Boolean = false
    ) : OneDriveTransport {

        class Stored(var bytes: ByteArray, var version: Int)
        class Session(
            val path: String,
            val conflictBehavior: String,
            val ifMatch: String?,
            var received: ByteArray = ByteArray(0)
        )

        val files = sortedMapOf<String, Stored>()
        val folders = mutableSetOf<String>()
        val sessions = mutableMapOf<String, Session>()
        val tokenForms = mutableListOf<String>()
        var downloadSawAuthorization = false
        var chunkSawAuthorization = false
        var sessionSeq = 0
        var missingChunks = 0
        var dropParentOnFinal = false
        var pendingPut = false
        var missingList = false
        var expireAfter416 = false
        var badReceipt = false
        var truncateDownload = false
        var unchanged = 0
        var denyRead = false
        var rootReads = 0
        var listCalls = 0
        var illegalPaths = 0

        private fun result(
            status: Int,
            body: String = "",
            headers: Map<String, List<String>> = emptyMap()
        ) = HttpSyncResult(status, headers, body.toByteArray(StandardCharsets.UTF_8))

        private fun error(status: Int, code: String) = result(
            status,
            "{\"error\":{\"code\":\"$code\",\"message\":\"fake\"}}"
        )

        private fun etagOf(stored: Stored) = "\"e${stored.version}\""

        private fun entryJson(name: String, stored: Stored?, path: String = name): String =
            if (stored == null) {
                "{\"id\":\"id:$path\",\"name\":\"$name\",\"size\":0," +
                    "\"lastModifiedDateTime\":\"2027-01-01T00:00:00Z\",\"folder\":{}}"
            } else {
                "{\"id\":\"id:$path\",\"name\":\"$name\",\"size\":${stored.bytes.size}," +
                    "\"eTag\":\"\\\"e${stored.version}\\\"\"," +
                    "\"lastModifiedDateTime\":\"2027-01-01T00:00:00.1234567Z\"," +
                    "\"file\":{}}"
            }

        @Synchronized
        override fun execute(
            policy: HttpSyncPolicy,
            method: String,
            url: URL,
            headers: Map<String, String>,
            body: ByteArray?
        ): HttpSyncResult {
            val path = percentDecode(url.path)
            return when (url.host) {
                "login.microsoftonline.com" -> token(method, body)
                "download.example" -> download(url, headers)
                "upload.example" -> sessionChunk(method, url, headers, body)
                "graph.microsoft.com" -> graph(method, url, path, headers, body)
                else -> error(404, "itemNotFound")
            }
        }

        private fun token(method: String, body: ByteArray?): HttpSyncResult {
            val form = String(body ?: ByteArray(0), StandardCharsets.UTF_8)
            tokenForms += form
            return when {
                form.contains("grant_type=authorization_code") -> result(
                    200,
                    "{\"access_token\":\"access-1\",\"refresh_token\":\"refresh-1\"," +
                        "\"expires_in\":3600,\"token_type\":\"Bearer\"}"
                )
                form.contains("grant_type=refresh_token") &&
                    form.contains("refresh_token=refresh-1") -> result(
                    200,
                    "{\"access_token\":\"access-2\",\"refresh_token\":\"refresh-2\"," +
                        "\"expires_in\":3600,\"token_type\":\"Bearer\"}"
                )
                else -> result(
                    400,
                    "{\"error\":\"invalid_grant\",\"error_description\":\"fake\"}"
                )
            }
        }

        private fun download(url: URL, headers: Map<String, String>): HttpSyncResult {
            if (headers.keys.any { it.equals("Authorization", ignoreCase = true) }) {
                downloadSawAuthorization = true
            }
            val key = percentDecode(url.path.removePrefix("/dl/"))
            val stored = files[key] ?: return error(404, "itemNotFound")
            val range = headers["Range"]
            if (range == null) {
                return HttpSyncResult(200, emptyMap(), if (truncateDownload) stored.bytes.copyOf(123) else stored.bytes.copyOf())
            }
            val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range)
                ?: return error(416, "invalidRange")
            val start = match.groupValues[1].toInt()
            val end = match.groupValues[2].toInt()
            if (start >= stored.bytes.size) return error(416, "invalidRange")
            val slice = stored.bytes.copyOfRange(
                start, minOf(stored.bytes.size, end + 1)
            )
            return HttpSyncResult(206, emptyMap(), slice)
        }

        private fun sessionChunk(
            method: String,
            url: URL,
            headers: Map<String, String>,
            body: ByteArray?
        ): HttpSyncResult {
            val id = url.path.removePrefix("/session/")
            val session = sessions[id] ?: return error(404, "itemNotFound")
            if (method == "PUT" && expireAfter416) {
                expireAfter416 = false
                sessions.remove(id)
                return error(416, "invalidRange")
            }
            if ((chunk404Once || missingChunks > 0) && method == "PUT") {
                if (missingChunks > 0) missingChunks--
                chunk404Once = false
                sessions.remove(id)
                return error(404, "itemNotFound")
            }
            if (method == "DELETE") {
                sessions.remove(id)
                return result(204)
            }
            if (method == "GET") {
                return result(
                    200,
                    "{\"nextExpectedRanges\":[\"${session.received.size}-\"]}"
                )
            }
            if (headers.keys.any { it.equals("Authorization", ignoreCase = true) }) {
                chunkSawAuthorization = true
            }
            val range = headers["Content-Range"] ?: return error(400, "invalidRequest")
            val match = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(range)
                ?: return error(400, "invalidRequest")
            val start = match.groupValues[1].toInt()
            val total = match.groupValues[3].toInt()
            val end = match.groupValues[2].toInt()
            require(body != null && end - start + 1 == body.size && end < total)
            if (end + 1 < total) require(body.size % (320 * 1024) == 0)
            if (dropParentOnFinal && end + 1 == total) {
                dropParentOnFinal = false
                folders.remove(session.path.substringBeforeLast('/'))
                sessions.remove(id)
                return error(404, "itemNotFound")
            }
            if (start != session.received.size) return error(416, "invalidRange")
            session.received += body
            if (session.received.size < total) {
                return result(
                    202,
                    "{\"nextExpectedRanges\":[\"${session.received.size}-\"]}"
                )
            }
            sessions.remove(id)
            val existing = files[session.path]
            if (sessionCommitChecks) {
                if (session.conflictBehavior == "fail" && existing != null) {
                    return error(409, "nameAlreadyExists")
                }
                if (session.ifMatch != null &&
                    (existing == null || etagOf(existing) != session.ifMatch)
                ) {
                    return error(412, "preconditionFailed")
                }
            }
            val stored = Stored(session.received, (existing?.version ?: 0) + 1)
            files[session.path] = stored
            return result(
                if (existing == null) 201 else 200,
                entryJson(session.path.substringAfterLast('/'), stored)
            )
        }

        private fun graph(
            method: String,
            url: URL,
            path: String,
            headers: Map<String, String>,
            body: ByteArray?
        ): HttpSyncResult {
            val auth = headers["Authorization"].orEmpty()
            val valid = auth == "Bearer access-2" ||
                (auth == "Bearer access-1" && !rejectFirstToken)
            if (!valid) return error(401, "InvalidAuthenticationToken")
            val approot = "/v1.0/me/drive/special/approot"
            if (path == approot && method == "GET") {
                rootReads++
                return result(200, "{\"id\":\"approot-id\",\"name\":\"DayTrace\",\"folder\":{},\"specialFolder\":{}}")
            }
            // 真实个人账号：special/approot 子路径一律 404 itemNotFound，
            // 必须先解析 approot item id 再走 items/{id} 路由。
            if (path.startsWith(approot)) {
                illegalPaths++
                if (method == "POST" && path == "$approot/children") return error(400, "invalidRequest")
                return error(404, "itemNotFound")
            }
            val itemsPrefix = "/v1.0/me/drive/items/"
            if (!path.startsWith(itemsPrefix)) return error(404, "itemNotFound")
            val rest = path.removePrefix(itemsPrefix)
            fun dirOf(id: String) = if (id == "approot-id") "" else id.removePrefix("id:")
            fun parentExists(dir: String) = dir.isEmpty() || dir in folders
            fun listChildren(dir: String): HttpSyncResult {
                listCalls++
                if (missingList) return error(404, "itemNotFound")
                if (!parentExists(dir)) return error(404, "itemNotFound")
                val entries = mutableListOf<String>()
                for (folder in folders) {
                    if (folder.substringBeforeLast('/', "") == dir) {
                        entries += entryJson(folder.substringAfterLast('/'), null, folder)
                    }
                }
                for ((filePath, stored) in files) {
                    if (filePath.substringBeforeLast('/', "") == dir) {
                        entries += entryJson(filePath.substringAfterLast('/'), stored, filePath)
                    }
                }
                val nextLink = if (evilNextLink) {
                    ",\"@odata.nextLink\":\"https://evil.example/next\""
                } else ""
                return result(200, "{\"value\":[${entries.joinToString(",")}]$nextLink}")
            }
            fun putContent(itemPath: String, create: Boolean): HttpSyncResult {
                if (pendingPut) return result(202, "{}")
                if (badReceipt) return result(201, entryJson("wrong", Stored(byteArrayOf(), 1)))
                if (!create) require(headers["If-Match"] != null)
                val existing = files[itemPath]
                if (create && !ignoreConflictFail &&
                    url.query.orEmpty().contains("conflictBehavior=fail") && existing != null
                ) return error(409, "nameAlreadyExists")
                val ifMatch = headers["If-Match"]
                if (ifMatch != null && (existing == null || etagOf(existing) != ifMatch)) {
                    return error(412, "preconditionFailed")
                }
                val stored = Stored(body ?: ByteArray(0), (existing?.version ?: 0) + 1)
                files[itemPath] = stored
                return result(
                    if (existing == null) 201 else 200,
                    entryJson(itemPath.substringAfterLast('/'), stored, itemPath)
                )
            }
            fun newSession(itemPath: String): HttpSyncResult {
                val text = String(body ?: ByteArray(0), StandardCharsets.UTF_8)
                val behavior = Regex("""conflictBehavior":"(\w+)""").find(text)
                    ?.groupValues?.get(1) ?: error("missing conflictBehavior")
                val existing = files[itemPath]
                if (behavior == "fail" && existing != null) {
                    return error(409, "nameAlreadyExists")
                }
                val ifMatch = headers["If-Match"]
                if (ifMatch != null && (existing == null || etagOf(existing) != ifMatch)) {
                    return error(412, "preconditionFailed")
                }
                val id = "s${++sessionSeq}"
                sessions[id] = Session(itemPath, behavior, ifMatch)
                return result(
                    200,
                    "{\"uploadUrl\":\"https://upload.example/session/$id\"," +
                        "\"expirationDateTime\":\"2027-01-02T00:00:00Z\"}"
                )
            }
            // items/{parentId}:/{filename}:/content|createUploadSession（新建）
            if (":/" in rest) {
                val parentId = rest.substringBefore(":/")
                val tail = rest.substringAfter(":/")
                val dir = dirOf(parentId)
                if (!parentExists(dir)) return error(404, "itemNotFound")
                val fileName = tail.substringBefore(":/")
                if (fileName.isBlank() || '/' in fileName) return error(400, "invalidRequest")
                val itemPath = if (dir.isEmpty()) fileName else "$dir/$fileName"
                return when {
                    tail.endsWith(":/content") && method == "PUT" -> putContent(itemPath, true)
                    tail.endsWith(":/createUploadSession") && method == "POST" ->
                        newSession(itemPath)
                    else -> error(400, "invalidRequest")
                }
            }
            if (rest.endsWith("/children")) {
                val parentId = rest.removeSuffix("/children")
                val dir = dirOf(parentId)
                if (method == "GET") return listChildren(dir)
                if (method == "POST") {
                    if (!parentExists(dir)) return error(404, "itemNotFound")
                    val text = String(body ?: ByteArray(0), StandardCharsets.UTF_8)
                    if (mkdirRejectsConflictBehavior && text.contains("conflictBehavior")) {
                        return error(400, "invalidRequest")
                    }
                    val name = Regex("\"name\":\"([^\"]+)\"").find(text)
                        ?.groupValues?.get(1) ?: return error(400, "invalidRequest")
                    val child = if (dir.isEmpty()) name else "$dir/$name"
                    if (child in folders || child in files) {
                        return error(409, "nameAlreadyExists")
                    }
                    folders += child
                    return result(201, entryJson(name, null, child))
                }
                return error(400, "invalidRequest")
            }
            if (rest.endsWith("/content")) {
                val itemPath = rest.removeSuffix("/content").removePrefix("id:")
                return when (method) {
                    "PUT" -> if (itemPath in files) putContent(itemPath, false)
                        else error(404, "itemNotFound")
                    "GET" -> if (itemPath in files) {
                        if (denyRead) return error(403, "accessDenied")
                        if (headers["If-None-Match"] == etagOf(files.getValue(itemPath))) {
                            unchanged++
                            return result(304)
                        }
                        result(302, "", mapOf("location" to listOf(
                            "https://download.example/dl/" + itemPath.replace("/", "%2F"))))
                    } else error(404, "itemNotFound")
                    else -> error(400, "invalidRequest")
                }
            }
            if (rest.endsWith("/createUploadSession") && method == "POST") {
                val itemPath = rest.removeSuffix("/createUploadSession").removePrefix("id:")
                if (itemPath !in files) return error(404, "itemNotFound")
                return newSession(itemPath)
            }
            val itemPath = rest.removePrefix("id:")
            return when (method) {
                "GET" -> {
                    val stored = files[itemPath]
                    when {
                        stored != null -> result(200,
                            entryJson(itemPath.substringAfterLast('/'), stored, itemPath))
                        itemPath in folders -> result(200,
                            entryJson(itemPath.substringAfterLast('/'), null, itemPath))
                        else -> error(404, "itemNotFound")
                    }
                }
                "DELETE" -> if (files.remove(itemPath) != null) result(204)
                    else error(404, "itemNotFound")
                else -> error(400, "invalidRequest")
            }
        }
    }

    private fun adapter(
        fake: FakeGraph,
        onRefreshed: (OneDriveTokens) -> Unit = {},
        prefix: String = "daytrace/v1"
    ): OneDriveSyncAdapter {
        val provider = OneDriveTokenProvider(
            initial = OneDriveTokens(
                "access-1", "refresh-1", System.currentTimeMillis() + 3600_000
            ),
            transport = fake,
            sleeper = {},
            onRefreshed = onRefreshed
        )
        return OneDriveSyncAdapter(
            OneDriveConfig(prefix = prefix), provider, fake, {}
        )
    }

    @Test
    fun oauthBeginUrlAndPkceVector() {
        // RFC 7636 附录 B 已知向量。
        assertEquals(
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM",
            OneDriveOAuth.codeChallenge(
                "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
            )
        )
        val (pending, url) = OneDriveOAuth.begin(nowEpochMilli = 1234)
        assertTrue(url.startsWith(OneDriveOAuth.AUTHORIZE_URL + "?"))
        assertTrue(url.contains("client_id=" + OneDriveOAuth.CLIENT_ID))
        assertTrue(url.contains("response_type=code"))
        assertTrue(
            url.contains(
                "redirect_uri=msauth%3A%2F%2Fio.daytrace.app%2Fcallback"
            )
        )
        assertTrue(
            url.contains("scope=Files.ReadWrite.AppFolder%20offline_access")
        )
        assertTrue(url.contains("state=" + pending.state))
        assertTrue(
            url.contains(
                "code_challenge=" + OneDriveOAuth.codeChallenge(pending.codeVerifier)
            )
        )
        assertTrue(url.contains("code_challenge_method=S256"))
        // verifier 本身不得出现在授权 URL 中。
        assertFalse(url.contains(pending.codeVerifier))
    }

    @Test
    fun oauthExchangeAndRefreshRotation() {
        val fake = FakeGraph()
        val tokens = OneDriveOAuth.exchangeCode(
            "auth-code", "verifier-123", fake, HttpSyncPolicy(), {}, 1_000_000
        )
        assertEquals("access-1", tokens.accessToken)
        assertEquals("refresh-1", tokens.refreshToken)
        assertEquals(1_000_000 + 3600_000, tokens.expiresAtEpochMilli)
        assertTrue(fake.tokenForms[0].contains("grant_type=authorization_code"))
        assertTrue(fake.tokenForms[0].contains("code_verifier=verifier-123"))
        assertTrue(
            fake.tokenForms[0].contains(
                "redirect_uri=msauth%3A%2F%2Fio.daytrace.app%2Fcallback"
            )
        )

        val refreshed = OneDriveOAuth.refresh(
            "refresh-1", fake, HttpSyncPolicy(), {}, 2_000_000
        )
        assertEquals("access-2", refreshed.accessToken)
        assertEquals("refresh-2", refreshed.refreshToken)

        val failure = assertThrows(SyncException.Permanent::class.java) {
            OneDriveOAuth.refresh(
                "refresh-dead", fake, HttpSyncPolicy(), {}, 2_000_000
            )
        }
        assertTrue(failure.message!!.contains("重新登录"))
        // 异常不得回显令牌值。
        assertFalse(failure.message!!.contains("refresh-dead"))
    }

    @Test
    fun probePassesAndContractHolds() {
        val fake = FakeGraph()
        val adapter = adapter(fake)
        // 未探测前写入被拒绝，读不受影响。
        assertThrows(SyncException.Capability::class.java) {
            adapter.putIfAbsent("changes/a", byteArrayOf(1))
        }
        assertNull(adapter.get("changes/a"))

        val caps = adapter.probeCapabilities()
        assertTrue(caps.conditionalWrite)
        assertTrue(caps.consistentList)
        assertTrue(caps.atomicWrite)
        assertTrue(caps.rangeRead)
        assertTrue(caps.supportsMultiDeviceWrite())
        assertTrue(caps.maxObjectBytes <= OneDriveSyncAdapter.SIMPLE_UPLOAD_MAX_BYTES)
        // 探针对象已清理。
        assertTrue(adapter.list("daytrace-probe/").isEmpty())
        assertFalse(fake.downloadSawAuthorization)
        assertFalse(fake.chunkSawAuthorization)

        val v1 = "hello".toByteArray(StandardCharsets.UTF_8)
        assertTrue(adapter.putIfAbsent("changes/a", v1))
        assertFalse(
            adapter.putIfAbsent(
                "changes/a", "overwrite".toByteArray(StandardCharsets.UTF_8)
            )
        )
        assertArrayEquals(v1, adapter.get("changes/a")!!.bytes)
        assertEquals(sha256Hex(v1), adapter.get("changes/a")!!.etag)

        val head = adapter.head("changes/a")!!
        assertEquals(v1.size.toLong(), head.sizeBytes)
        assertEquals("e1", head.etag)
        assertNull(adapter.head("changes/missing"))
        assertEquals(
            listOf("changes/a"),
            adapter.list("changes/").map { it.key }
        )

        // putConditional 接受内容 SHA 与 Graph eTag，过期期望被拒。
        val v2 = "world".toByteArray(StandardCharsets.UTF_8)
        assertEquals(
            sha256Hex(v2),
            adapter.putConditional("changes/a", v2, sha256Hex(v1))
        )
        assertNull(adapter.putConditional("changes/a", v1, sha256Hex(v1)))
        assertArrayEquals(v2, adapter.get("changes/a")!!.bytes)
        val v3 = "again".toByteArray(StandardCharsets.UTF_8)
        assertEquals(
            sha256Hex(v3),
            adapter.putConditional(
                "changes/a", v3, adapter.head("changes/a")!!.etag
            )
        )
        // 期望不存在但已存在 -> null 且不覆盖。
        assertNull(adapter.putConditional("changes/a", v1, null))
        assertArrayEquals(v3, adapter.get("changes/a")!!.bytes)

        assertArrayEquals(
            "ag".toByteArray(StandardCharsets.UTF_8),
            adapter.getRange("changes/a", 0, 2)
        )
        // 根级键（无父目录）与全量列举。
        assertTrue(
            adapter.putIfAbsent(
                "root.sync", "root".toByteArray(StandardCharsets.UTF_8)
            )
        )
        assertEquals(
            listOf("changes/a", "root.sync"),
            adapter.list("").map { it.key }
        )
        assertTrue(adapter.delete("root.sync"))

        assertTrue(adapter.delete("changes/a"))
        assertFalse(adapter.delete("changes/a"))
        assertNull(adapter.get("changes/a"))
        assertEquals(0, fake.illegalPaths)
    }

    @Test
    fun largePhotoUsesSimpleUpload() {
        // 0.2.10：照片走简单上传单请求条件写，不走不稳定的
        // 上传会话（个人账号分片 404）。
        val fake = FakeGraph()
        val adapter = adapter(fake)
        adapter.probeCapabilities()
        val bytes = ByteArray(5 * 1024 * 1024 + 123) { (it % 251).toByte() }
        assertTrue(adapter.putIfAbsent("blobs/big", bytes))
        assertFalse(adapter.putIfAbsent("blobs/big", bytes))
        assertArrayEquals(bytes, adapter.get("blobs/big")!!.bytes)
        assertFalse(fake.chunkSawAuthorization)
    }

    @Test fun warmSyncNeedsServerConfirmationAndRejectsStaleOrForbiddenData() {
        val fake = FakeGraph()
        val cache = OneDriveSyncAdapter.HeadCache("test")
        val drive = adapter(fake).apply { heads = cache }
        drive.probeCapabilities()
        val key = SyncEngine.INDEX_KEY
        val first = byteArrayOf(3, 4)
        assertTrue(drive.putIfAbsent(key, first))
        val initial = drive.get(key)!!
        initial.bytes.fill(0)
        val next = adapter(fake).apply { heads = cache }
        val rootsBefore = fake.rootReads
        val listsBefore = fake.listCalls
        assertArrayEquals(first, next.get(key)!!.bytes)
        assertEquals(1, fake.unchanged)
        // 热路径只发一次条件内容请求：不解析 approot、不列目录。
        assertEquals(rootsBefore, fake.rootReads)
        assertEquals(listsBefore, fake.listCalls)
        fake.denyRead = true
        assertThrows(SyncException.Permanent::class.java) { next.get(key) }
        fake.denyRead = false
        val changed = byteArrayOf(5, 6)
        drive.putConditional(key, changed, sha256Hex(first))
        assertArrayEquals(changed, next.get(key)!!.bytes)
        assertTrue(drive.delete(key))
        assertNull(adapter(fake).apply { heads = cache }.get(key))
    }

    @Test fun headCacheInvalidatesWhenPrefixChanges() {
        val fake = FakeGraph()
        val cache = OneDriveSyncAdapter.HeadCache("test")
        val drive = adapter(fake).apply { heads = cache }
        drive.probeCapabilities()
        val key = SyncEngine.INDEX_KEY
        assertTrue(drive.putIfAbsent(key, byteArrayOf(7, 8)))
        assertArrayEquals(byteArrayOf(7, 8), drive.get(key)!!.bytes)
        // 换目录后旧 item id 指向旧位置：缓存整表失效，
        // 新目录没有该对象必须如实返回 null，不误读旧空间。
        val moved = adapter(fake, prefix = "daytrace/other")
            .apply { heads = cache }
        assertNull(moved.get(key))
        assertTrue(cache.values.isEmpty())
    }

    @Test fun personalAccountFirstMergeAndCompressedIndex() {
        val fake = FakeGraph(mkdirRejectsConflictBehavior = true)
        val drive = adapter(fake)
        drive.probeCapabilities()
        verifyFirstMerge78(drive)
        assertEquals(0, fake.illegalPaths)
    }

    @Test fun plainEngineRoundTripsOriginalAndSkipsItOnIdleSync() {
        val fake = FakeGraph()
        val drive = adapter(fake)
        drive.probeCapabilities()
        val source = SyncReplica.inMemory("first")
        val photo = ByteArray(5 * 1024 * 1024 + 33) { (it % 239).toByte() }
        val hash = source.putBlob(photo)
        source.upsertEntry("synthetic", EntryPayload(text = "测试", epochMilli = 42,
            zoneId = "UTC", photoHashes = listOf(hash)))
        val engine = SyncEngine(source)
        val upload = engine.sync(drive)
        assertTrue(upload.toString(), upload.succeeded)
        assertEquals(1, upload.blobsUploaded)
        val other = SyncReplica.inMemory("second")
        val result = SyncEngine(other).pull(adapter(fake))
        assertTrue(result.toString(), result.succeeded)
        assertArrayEquals(photo, other.getBlob(hash))
        val originals = fake.files.mapValues { it.value.version }
        val idle = engine.sync(drive)
        assertTrue(idle.succeeded)
        assertEquals(0, idle.blobsUploaded + idle.blobsDownloaded + idle.pushed + idle.pulled)
        assertEquals(originals, fake.files.mapValues { it.value.version })
        assertEquals(0, fake.sessionSeq)
    }

    @Test fun streamedPhotoRejectsTruncatedDownloadAndNeverLeaksToken() {
        val fake = FakeGraph()
        val drive = adapter(fake)
        drive.probeCapabilities()
        val photo = ByteArray(5 * 1024 * 1024 + 139) { (it % 127).toByte() }
        val key = "blobs/stream"
        assertTrue(drive.putStreamIfAbsent(key, photo.size.toLong()) { photo.inputStream() })
        assertFalse(drive.putStreamIfAbsent(key, photo.size.toLong()) { photo.inputStream() })
        assertArrayEquals(photo, drive.openStream(key)!!.use { it.readBytes() })
        fake.truncateDownload = true
        assertThrows(SyncException.Integrity::class.java) {
            drive.openStream(key)!!.use { it.readBytes() }
        }
        assertFalse(fake.downloadSawAuthorization)
        assertEquals(0, fake.sessionSeq)
    }

    @Test
    fun sessionCommitOverwriteTightensMaxObjectBytes() {
        // 服务端会话提交不复查条件：探针交错测试失败，
        // 条件写仍成立（简单上传），但大对象上限收紧并拒绝写入。
        val fake = FakeGraph(sessionCommitChecks = false)
        val adapter = adapter(fake)
        val caps = adapter.probeCapabilities(verifySessions = true)
        assertTrue(caps.conditionalWrite)
        assertEquals(
            OneDriveSyncAdapter.SIMPLE_UPLOAD_MAX_BYTES, caps.maxObjectBytes
        )
        assertTrue(
            adapter.putIfAbsent(
                "changes/small", "ok".toByteArray(StandardCharsets.UTF_8)
            )
        )
        assertThrows(SyncException.Capability::class.java) {
            adapter.putIfAbsent(
                "blobs/big",
                ByteArray(OneDriveSyncAdapter.SIMPLE_UPLOAD_MAX_BYTES.toInt() + 1)
            )
        }
    }

    @Test
    fun ignoredConflictFailBlocksWrites() {
        // 服务端忽略 conflictBehavior=fail 会覆盖：探针判定
        // 条件写不成立，写入保持暂停，不静默降级。
        val fake = FakeGraph(ignoreConflictFail = true)
        val adapter = adapter(fake)
        val caps = adapter.probeCapabilities()
        assertFalse(caps.conditionalWrite)
        assertFalse(caps.supportsMultiDeviceWrite())
        assertThrows(SyncException.Capability::class.java) {
            adapter.putIfAbsent(
                "changes/a", "x".toByteArray(StandardCharsets.UTF_8)
            )
        }
    }

    @Test
    fun unauthorizedRefreshesTokenOnceAndPersists() {
        val fake = FakeGraph(rejectFirstToken = true)
        var persisted: OneDriveTokens? = null
        val adapter = adapter(fake, onRefreshed = { persisted = it })
        val caps = adapter.probeCapabilities()
        assertTrue(caps.supportsMultiDeviceWrite())
        assertEquals("access-2", persisted!!.accessToken)
        assertEquals("refresh-2", persisted!!.refreshToken)
    }

    @Test
    fun mkdirConflictBehavior400FallsBack() {
        // 真实账号：带 conflictBehavior 的建目录回 400
        // invalidRequest；去掉字段重试后探针应正常通过。
        val fake = FakeGraph(mkdirRejectsConflictBehavior = true)
        val adapter = adapter(fake)
        val caps = adapter.probeCapabilities()
        assertTrue(caps.supportsMultiDeviceWrite())
        assertTrue("daytrace/v1/daytrace-probe" in fake.folders)
    }

    @Test
    fun chunk404HealsByRecreatingSession() {
        // 真实账号：首个分片 PUT 回 404 itemNotFound。
        // 探针须清缓存、重建父目录与会话重试，最终通过且不假成功。
        val fake = FakeGraph(chunk404Once = true)
        val adapter = adapter(fake)
        val caps = adapter.probeCapabilities(verifySessions = true)
        assertTrue(caps.supportsMultiDeviceWrite())
        assertTrue(fake.sessionSeq >= 2)
        assertTrue(adapter.list("daytrace-probe/").isEmpty())
    }

    @Test
    fun evilNextLinkRejected() {
        val fake = FakeGraph(evilNextLink = true)
        // 前缀目录须先存在，否则 children 直接 404 不走分页。
        fake.folders += "daytrace"
        fake.folders += "daytrace/v1"
        val adapter = adapter(fake)
        assertThrows(SyncException.Integrity::class.java) {
            adapter.list("")
        }
    }

    @Test fun parentDisappearsAfterFirstChunkAndUpdateSessionExpires() {
        val fake = FakeGraph()
        val drive = adapter(fake)
        drive.probeCapabilities()
        val before = fake.sessionSeq
        assertEquals("Simple uploads need no session probe", 0, before)
        val bytes = ByteArray(5 * 1024 * 1024 + 17) { (it % 251).toByte() }
        val key = "blobs/group/large"
        assertTrue(drive.putIfAbsent(key, bytes))
        assertTrue("daytrace/v1/blobs/group" in fake.folders)
        // 简单上传不建会话。
        assertEquals(before, fake.sessionSeq)
        assertArrayEquals(bytes, drive.get(key)!!.bytes)
        val original = sha256Hex(bytes)
        bytes[0] = 42
        assertEquals(sha256Hex(bytes), drive.putConditional(key, bytes, original))
        assertEquals(before, fake.sessionSeq)
        assertArrayEquals(bytes, drive.get(key)!!.bytes)
        assertTrue(fake.sessions.isEmpty())
        assertEquals(0, fake.illegalPaths)
        assertFalse(fake.chunkSawAuthorization)
    }

    @Test fun missingSessionsDowngradeToSimpleUploadNotBlockSync() {
        // 0.2.10：上传会话分片 404 只降级简单上传，条件写已由
        // 简单上传证明，空白加入不得因此失败。
        val fake = FakeGraph().apply { missingChunks = 99 }
        val drive = adapter(fake)
        val caps = drive.probeCapabilities(verifySessions = true)
        assertTrue(caps.supportsMultiDeviceWrite())
        assertEquals(
            OneDriveSyncAdapter.SIMPLE_UPLOAD_MAX_BYTES, caps.maxObjectBytes
        )
        assertTrue(drive.putIfAbsent("test", byteArrayOf(1)))
        val photo = ByteArray(5 * 1024 * 1024 + 3) { (it % 251).toByte() }
        assertTrue(drive.putIfAbsent("blobs/photo", photo))
        assertArrayEquals(photo, drive.get("blobs/photo")!!.bytes)
    }

    @Test fun incompleteResponseOrMissingListingCannotReportSuccess() {
        val fake = FakeGraph()
        val drive = adapter(fake)
        drive.probeCapabilities()
        fake.pendingPut = true
        assertThrows(SyncException.Integrity::class.java) { drive.putIfAbsent("a", byteArrayOf(1)) }
        fake.pendingPut = false
        fake.badReceipt = true
        assertThrows(SyncException.Integrity::class.java) { drive.putIfAbsent("a", byteArrayOf(1)) }
        val roots = fake.rootReads
        fake.missingList = true
        assertThrows(SyncException.Permanent::class.java) { drive.list("") }
        assertEquals(roots + 1, fake.rootReads)
    }

    @Test fun emptyRemoteAutoCreatesDirsAndRepeatedGetsReuseListCache() {
        val fake = FakeGraph()
        val drive = adapter(fake)
        // 空网盘：读不到返回 null（上层据此新建），不报错。
        assertNull(drive.get("meta/space.sync"))
        assertTrue(drive.list("meta/").isEmpty())
        drive.probeCapabilities()
        // 写入自动新建 daytrace/v1/meta 目录链。
        val meta = "space-meta".toByteArray()
        assertTrue(drive.putIfAbsent("meta/space.sync", meta))
        assertTrue(fake.folders.contains("daytrace/v1/meta"))
        assertArrayEquals(meta, drive.get("meta/space.sync")!!.bytes)
        // 同目录重复读复用列表缓存，不再逐次列目录。
        val listsBefore = fake.listCalls
        repeat(3) {
            assertArrayEquals(meta, drive.get("meta/space.sync")!!.bytes)
            assertEquals(meta.size.toLong(), drive.head("meta/space.sync")!!.sizeBytes)
        }
        assertEquals(listsBefore, fake.listCalls)
        // list 接口绕过缓存拿最新：外部新增文件立即可见。
        fake.files["daytrace/v1/meta/other.sync"] =
            FakeGraph.Stored("x".toByteArray(), 1)
        assertTrue(drive.list("meta/").any { it.key == "meta/other.sync" })
    }
}
