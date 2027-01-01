package io.daytrace.app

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
        var mkdirRejectsConflictBehavior: Boolean = false
    ) : OneDriveTransport {

        class Stored(var bytes: ByteArray, var version: Int)
        class Session(
            val path: String,
            val conflictBehavior: String,
            val ifMatch: String?,
            var received: ByteArray = ByteArray(0)
        )

        val files = sortedMapOf<String, Stored>()
        val mkdirParents = mutableListOf<String>()
        var raceOnCreate = false
        var wrongFolder = false
        val folders = mutableSetOf<String>()
        val sessions = mutableMapOf<String, Session>()
        val tokenForms = mutableListOf<String>()
        var downloadSawAuthorization = false
        var chunkSawAuthorization = false
        private var sessionSeq = 0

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

        private fun entryJson(name: String, stored: Stored?): String =
            if (stored == null) {
                "{\"id\":\"id!$name\",\"name\":\"$name\",\"size\":0," +
                    "\"lastModifiedDateTime\":\"2027-01-01T00:00:00Z\",\"folder\":{}}"
            } else {
                "{\"name\":\"$name\",\"size\":${stored.bytes.size}," +
                    "\"eTag\":\"\\\"e${stored.version}\\\"\"," +
                    "\"lastModifiedDateTime\":\"2027-01-01T00:00:00.1234567Z\"," +
                    "\"file\":{}}"
            }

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
                return HttpSyncResult(200, emptyMap(), stored.bytes.copyOf())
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
            if (start != session.received.size) return error(416, "invalidRange")
            session.received += body ?: ByteArray(0)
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
            if (path == approot) {
                return result(200, "{\"id\":\"root!0\",\"name\":\"DayTrace\",\"folder\":{},\"specialFolder\":{}}")
            }
            // 子条目列举 / 建目录
            val parentId = Regex("/v1.0/me/drive/items/([^/]+)/children").matchEntire(path)?.groupValues?.get(1)
            if (method == "POST" && path.endsWith("/children") && parentId == null) return error(400, "invalidRequest")
            if (parentId != null || path == "$approot/children" || path.endsWith(":/children")) {
                val dir = if (parentId != null) {
                    mkdirParents += parentId
                    if (parentId == "root!0") "" else folders.single { "id!" + it.substringAfterLast('/') == parentId }
                } else if (path == "$approot/children") {
                    ""
                } else {
                    path.removePrefix("$approot:/").removeSuffix(":/children")
                }
                if (method == "POST") {
                    val text = String(body ?: ByteArray(0), StandardCharsets.UTF_8)
                    assertEquals("application/json", headers["Content-Type"])
                    assertTrue(text.contains(""""folder":{}"""))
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
                    if (raceOnCreate) return error(409, "nameAlreadyExists")
                    return result(201, entryJson(if (wrongFolder) "renamed" else name, null))
                }
                if (dir.isNotEmpty() && dir !in folders) {
                    return error(404, "itemNotFound")
                }
                val entries = mutableListOf<String>()
                for (folder in folders) {
                    val parent = folder.substringBeforeLast('/', "")
                    if (parent == dir) entries += entryJson(folder.substringAfterLast('/'), null)
                }
                for ((filePath, stored) in files) {
                    val parent = filePath.substringBeforeLast('/', "")
                    if (parent == dir) {
                        entries += entryJson(filePath.substringAfterLast('/'), stored)
                    }
                }
                val nextLink = if (evilNextLink) {
                    ",\"@odata.nextLink\":\"https://evil.example/next\""
                } else {
                    ""
                }
                return result(200, "{\"value\":[${entries.joinToString(",")}]$nextLink}")
            }
            val remote = path.removePrefix("$approot:/")
            val itemPath = remote.substringBefore(":/")
            return when {
                remote.endsWith(":/content") && method == "PUT" -> {
                    val query = url.query.orEmpty()
                    val existing = files[itemPath]
                    if (!ignoreConflictFail &&
                        query.contains("conflictBehavior=fail") && existing != null
                    ) {
                        return error(409, "nameAlreadyExists")
                    }
                    val ifMatch = headers["If-Match"]
                    if (ifMatch != null &&
                        (existing == null || etagOf(existing) != ifMatch)
                    ) {
                        return error(412, "preconditionFailed")
                    }
                    val stored = Stored(body ?: ByteArray(0), (existing?.version ?: 0) + 1)
                    files[itemPath] = stored
                    result(
                        if (existing == null) 201 else 200,
                        entryJson(itemPath.substringAfterLast('/'), stored)
                    )
                }
                remote.endsWith(":/content") && method == "GET" -> {
                    if (itemPath !in files) {
                        error(404, "itemNotFound")
                    } else {
                        result(
                            302, "",
                            mapOf(
                                "location" to listOf(
                                    "https://download.example/dl/" +
                                        itemPath.replace("/", "%2F")
                                )
                            )
                        )
                    }
                }
                remote.endsWith(":/createUploadSession") && method == "POST" -> {
                    val text = String(body ?: ByteArray(0), StandardCharsets.UTF_8)
                    val behavior = Regex("conflictBehavior\":\"(\\w+)\"").find(text)
                        ?.groupValues?.get(1) ?: "fail"
                    val existing = files[itemPath]
                    if (behavior == "fail" && existing != null) {
                        return error(409, "nameAlreadyExists")
                    }
                    val ifMatch = headers["If-Match"]
                    if (ifMatch != null &&
                        (existing == null || etagOf(existing) != ifMatch)
                    ) {
                        return error(412, "preconditionFailed")
                    }
                    val id = "s${++sessionSeq}"
                    sessions[id] = Session(itemPath, behavior, ifMatch)
                    result(
                        200,
                        "{\"uploadUrl\":\"https://upload.example/session/$id\"," +
                            "\"expirationDateTime\":\"2027-01-02T00:00:00Z\"}"
                    )
                }
                method == "GET" -> {
                    val stored = files[itemPath]
                    when {
                        stored != null -> result(
                            200, entryJson(itemPath.substringAfterLast('/'), stored)
                        )
                        itemPath in folders -> result(
                            200, entryJson(itemPath.substringAfterLast('/'), null)
                        )
                        else -> error(404, "itemNotFound")
                    }
                }
                method == "DELETE" -> {
                    if (files.remove(itemPath) != null) {
                        result(204)
                    } else {
                        error(404, "itemNotFound")
                    }
                }
                else -> error(400, "invalidRequest")
            }
        }
    }

    private fun adapter(
        fake: FakeGraph,
        onRefreshed: (OneDriveTokens) -> Unit = {}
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
            OneDriveConfig(prefix = "daytrace/v1"), provider, fake, {}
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
        assertTrue(caps.maxObjectBytes > OneDriveSyncAdapter.SIMPLE_UPLOAD_MAX_BYTES)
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
    }

    @Test
    fun largeObjectUsesUploadSession() {
        val fake = FakeGraph()
        val adapter = adapter(fake)
        adapter.probeCapabilities()
        val bytes = ByteArray(5 * 1024 * 1024 + 123) { (it % 251).toByte() }
        assertTrue(adapter.putIfAbsent("blobs/big", bytes))
        assertFalse(adapter.putIfAbsent("blobs/big", bytes))
        assertArrayEquals(bytes, adapter.get("blobs/big")!!.bytes)
        assertFalse(fake.chunkSawAuthorization)
    }

    @Test
    fun sessionCommitOverwriteTightensMaxObjectBytes() {
        // 服务端会话提交不复查条件：探针交错测试失败，
        // 条件写仍成立（简单上传），但大对象上限收紧并拒绝写入。
        val fake = FakeGraph(sessionCommitChecks = false)
        val adapter = adapter(fake)
        val caps = adapter.probeCapabilities()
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
        val adapter = adapter(fake) { persisted = it }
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

    @Test fun usesAppRootAndVerifiedParentIdsAndSkipsExistingFolders() {
        val fake = FakeGraph().apply { raceOnCreate = true }
        adapter(fake).probeCapabilities()
        assertEquals(listOf("root!0", "id!daytrace", "id!v1"), fake.mkdirParents)
        fake.mkdirParents.clear()
        adapter(fake).probeCapabilities()
        assertTrue(fake.mkdirParents.isEmpty())
    }

    @Test fun tokenCannotSubstituteAnUnrelatedScope() {
        val transport = OneDriveTransport { _, _, _, _, _ ->
            HttpSyncResult(200, emptyMap(),
                """{"token_type":"Bearer","access_token":"test","refresh_token":"fixture","scope":"User.Read"}""".toByteArray())
        }
        assertThrows(SyncException.Permanent::class.java) {
            OneDriveOAuth.refresh("test", transport = transport, sleeper = {})
        }
    }

    @Test fun ambiguousAndDeepGraphResponsesAreRejected() {
        for (invalid in listOf("""{"id":"A","id":"B"}""", """{"a":""" + "[".repeat(2000) + "]".repeat(2000) + "}")) {
            assertThrows(SyncException.Integrity::class.java) {
                io.daytrace.app.sync.MiniJson.parseObject(invalid, "Graph")
            }
        }
    }

    @Test fun cannotFollowRenamedFolderOrInvalidPrefix() {
        val fake = FakeGraph().apply { wrongFolder = true }
        assertThrows(SyncException.Integrity::class.java) { adapter(fake).probeCapabilities() }
        assertTrue(fake.files.isEmpty())
        for (name in listOf("name.", "a:b", "foo/ bad", "day?trace", "a|b"))
            assertThrows(IllegalArgumentException::class.java) { OneDriveConfig(prefix = name) }
    }

    @Test
    fun evilNextLinkRejected() {
        val fake = FakeGraph(evilNextLink = true)
        // 前缀目录须先存在，否则 children 直接 404 不走分页。
        fake.folders += "daytrace/v1"
        val adapter = adapter(fake)
        assertThrows(SyncException.Integrity::class.java) {
            adapter.list("")
        }
    }
}
