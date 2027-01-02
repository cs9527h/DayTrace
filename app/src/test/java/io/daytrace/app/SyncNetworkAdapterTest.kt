package io.daytrace.app

import io.daytrace.app.sync.S3Config
import io.daytrace.app.sync.S3SigV4
import io.daytrace.app.sync.S3SyncAdapter
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.WebDavConfig
import io.daytrace.app.sync.WebDavSyncAdapter
import io.daytrace.app.sync.sha256Hex
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * S3 / WebDAV 适配器隔离协议测试：启动 tools/sync_mock_server.py
 * （Python 标准库 mock，服务端校验 SigV4 与条件头），经 localhost
 * 真实 HTTP 跑通契约、冲突、分页、损坏与响应丢失。
 *
 * 明确边界：mock 通过不等于真实服务兼容。MinIO / Nextcloud / 坚果云 /
 * Cloudflare R2 / 阿里云 OSS 均未真实验证，上线前须用真实账号复测。
 * 无 python3 或找不到 mock 脚本时整类跳过（Assume），不假装通过。
 * JVM 直连 loopback 被环境网络策略拦截时（如 Muse other_tcp=Deny），
 * 网络用例同样 Assume 跳过并在报告中显式计数，纯逻辑用例照常运行；
 * 放行后重跑本类即完成真实 HTTP 验证。
 */
class SyncNetworkAdapterTest {

    companion object {
        private var process: Process? = null
        private var port: Int = -1

        /** JVM 能否直连 loopback mock；不能时网络用例跳过。 */
        var reachable: Boolean = false

        @BeforeClass
        @JvmStatic
        fun startMock() {
            val script = locateMockScript()
            assumeTrue("找不到 tools/sync_mock_server.py，跳过网络适配器测试", script != null)
            val proc = try {
                ProcessBuilder("python3", script!!.absolutePath, "--port", "0")
                    .redirectErrorStream(true)
                    .start()
            } catch (e: Exception) {
                assumeTrue("无法启动 python3 mock: ${e.message}", false)
                return
            }
            process = proc
            val reader = proc.inputStream.bufferedReader()
            val line = reader.readLine()
            assumeTrue("mock 未报告端口: $line", line != null && line.startsWith("PORT "))
            port = line!!.removePrefix("PORT ").trim().toInt()
            reachable = try {
                val connection = URL("http://127.0.0.1:$port/__control__?action=reset")
                    .openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.connectTimeout = 3000
                connection.readTimeout = 3000
                val ok = connection.responseCode == 200
                connection.disconnect()
                ok
            } catch (_: Exception) {
                false
            }
            if (!reachable) {
                System.err.println(
                    "SyncNetworkAdapterTest: JVM 直连 loopback 被拦截，" +
                        "网络用例将跳过（放行 other_tcp 后重跑）"
                )
            }
        }

        @AfterClass
        @JvmStatic
        fun stopMock() {
            process?.destroy()
            process?.waitFor(5, TimeUnit.SECONDS)
            process = null
        }

        private fun locateMockScript(): File? {
            System.getProperty("daytrace.mockScript")?.let {
                val file = File(it)
                if (file.isFile) return file
            }
            var dir: File? = File(System.getProperty("user.dir")).absoluteFile
            repeat(6) {
                val candidate = File(dir, "tools/sync_mock_server.py")
                if (candidate.isFile) return candidate
                dir = dir?.parentFile
            }
            return null
        }
    }

    @Before
    fun resetMock() {
        if (reachable) control("action=reset")
    }

    private fun assumeReachable() {
        assumeTrue("JVM 直连 loopback 被环境网络策略拦截，跳过网络用例", reachable)
    }

    private fun control(query: String) {
        val connection = URL("http://127.0.0.1:$port/__control__?$query")
            .openConnection() as HttpURLConnection
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(0)
        assertEquals("mock 控制端点应成功: $query", 200, connection.responseCode)
        connection.disconnect()
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun s3Adapter(
        bucket: String = "testbucket",
        secret: String = "test-secret",
        multipartThresholdBytes: Long = 16L * 1024 * 1024,
        partSizeBytes: Long = 8L * 1024 * 1024
    ): S3SyncAdapter {
        assumeReachable()
        return S3SyncAdapter(
            S3Config(
                endpoint = "http://127.0.0.1:$port",
                region = "us-east-1",
                bucket = bucket,
                accessKeyId = "test-access",
                secretAccessKey = secret,
                prefix = "daytrace/v1",
                pathStyle = true,
                allowInsecureLocalhost = true,
                multipartThresholdBytes = multipartThresholdBytes,
                partSizeBytes = partSizeBytes,
                baseRetryDelayMs = 1,
                maxRetryDelayMs = 5
            ),
            sleeper = {}
        )
    }

    private fun davAdapter(
        password: String = "test-app-password",
        prefix: String = "daytrace",
        basePath: String = "/dav"
    ): WebDavSyncAdapter {
        assumeReachable()
        return WebDavSyncAdapter(
            WebDavConfig(
                baseUrl = "http://127.0.0.1:$port$basePath",
                username = "test-user",
                password = password,
                prefix = prefix,
                allowInsecureLocalhost = true,
                baseRetryDelayMs = 1,
                maxRetryDelayMs = 5
            ),
            sleeper = {}
        )
    }

    // ---- SigV4 已知向量与配置安全 ----

    @Test
    fun sigV4MatchesAwsDocumentedVector() {
        // AWS 官方文档 GET Object 示例（公开示例凭据与期望签名）。
        val headers = mapOf(
            "host" to "examplebucket.s3.amazonaws.com",
            "range" to "bytes=0-9",
            "x-amz-content-sha256" to
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            "x-amz-date" to "20130524T000000Z"
        )
        val canonical = S3SigV4.canonicalRequest(
            "GET", "/test.txt", emptyMap(), headers,
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        )
        assertEquals(
            "7344ae5b7ee6c3e7e6b0fe0640412a37625d1fbfff95c48bbb2dc43964946972",
            sha256Hex(canonical)
        )
        val authorization = S3SigV4.authorizationHeader(
            method = "GET",
            canonicalUri = "/test.txt",
            query = emptyMap(),
            headers = headers,
            payloadHashHex =
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            accessKeyId = "AKIA" + "IOSFODNN7EXAMPLE",
            secretAccessKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            region = "us-east-1",
            amzDate = "20130524T000000Z"
        )
        assertEquals(
            "AWS4-HMAC-SHA256 " +
                "Credential=" + "AKIA" + "IOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, " +
                "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, " +
                "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
            authorization
        )
    }

    @Test
    fun httpsEnforcedAndCredentialsRedacted() {
        // 远程明文端点一律拒绝，即使打开 localhost 测试开关。
        assertThrows(IllegalArgumentException::class.java) {
            S3SyncAdapter(
            S3Config(
                    endpoint = "http://s3.example.com", region = "us-east-1",
                    bucket = "b", accessKeyId = "ak", secretAccessKey = "sk",
                    allowInsecureLocalhost = true
                )
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            WebDavSyncAdapter(
            WebDavConfig(
                    baseUrl = "http://dav.example.com/dav",
                    username = "u", password = "p", allowInsecureLocalhost = true
                )
            )
        }
        // localhost 明文也必须显式打开开关。
        assertThrows(IllegalArgumentException::class.java) {
            S3SyncAdapter(
            S3Config(
                    endpoint = "http://127.0.0.1:$port", region = "us-east-1",
                    bucket = "b", accessKeyId = "ak", secretAccessKey = "sk"
                )
            )
        }
        val s3Config = S3Config(
            endpoint = "https://s3.example.com", region = "us-east-1",
            bucket = "b", accessKeyId = "access-key-123456",
            secretAccessKey = "super-secret-value", sessionToken = "token-value-789"
        )
        assertFalse(s3Config.toString().contains("super-secret-value"))
        assertFalse(s3Config.toString().contains("token-value-789"))
        assertFalse(s3Config.toString().contains("access-key-123456"))
        val davConfig = WebDavConfig(
            baseUrl = "https://dav.example.com/dav",
            username = "some-user", password = "app-password-value"
        )
        assertFalse(davConfig.toString().contains("app-password-value"))
    }

    @Test
    fun bitifulEndpointRegionAutoCorrected() {
        // 缤纷云只有 cn-east-1：填 us-east-1/无协议/桶域名都纠正。
        val adapter = S3SyncAdapter(
            S3Config(
                endpoint = "reeden66.s3.bitiful.net", region = "us-east-1",
                bucket = "reeden66", accessKeyId = "ak",
                secretAccessKey = "sk"
            )
        )
        assertEquals("cn-east-1", adapter.effectiveRegion)
    }

    // ---- 共享契约（与 SyncAdapterContractTest 同语义子集） ----

    private fun runNetworkContract(adapter: SyncAdapter) {
        assertNull(adapter.get("changes/none.sync"))
        assertNull(adapter.head("changes/none.sync"))
        assertFalse(adapter.delete("changes/none.sync"))
        assertTrue(adapter.list("changes/").isEmpty())

        val first = "first-bytes".toByteArray()
        assertTrue(adapter.putIfAbsent("changes/a.sync", first))
        // 冲突：已存在不覆盖、返回 false，引擎靠读回校验收敛。
        assertFalse(adapter.putIfAbsent("changes/a.sync", "other".toByteArray()))
        assertArrayEquals(first, adapter.get("changes/a.sync")!!.bytes)

        val meta = adapter.head("changes/a.sync")!!
        assertEquals(sha256Hex(first), meta.etag)
        assertEquals(first.size.toLong(), meta.sizeBytes)
        assertEquals(meta.etag, adapter.get("changes/a.sync")!!.etag)

        assertTrue(adapter.putIfAbsent("blobs/empty", ByteArray(0)))
        assertEquals(0, adapter.get("blobs/empty")!!.bytes.size)
        assertEquals(sha256Hex(ByteArray(0)), adapter.head("blobs/empty")!!.etag)

        for (name in listOf("c", "b", "e", "d")) {
            assertTrue(adapter.putIfAbsent("changes/$name.sync", name.toByteArray()))
        }
        assertEquals(
            listOf("a", "b", "c", "d", "e").map { "changes/$it.sync" },
            adapter.list("changes/").map { it.key }
        )
        // 分页：逐页推进、无重复无遗漏、穷尽后游标为 null。
        val seen = mutableListOf<String>()
        var cursor: String? = null
        while (true) {
            val page = adapter.listPage("changes/", cursor, 2)
            seen += page.metas.map { it.key }
            cursor = page.nextCursor ?: break
        }
        assertEquals(listOf("a", "b", "c", "d", "e").map { "changes/$it.sync" }, seen)
        assertTrue(adapter.listPage("changes/", "changes/e.sync", 2).metas.isEmpty())

        // 条件写：期望不存在 / etag 匹配 / 过期 etag 被拒。
        val v1 = "index-v1".toByteArray()
        val v2 = "index-v2".toByteArray()
        assertEquals(sha256Hex(v1), adapter.putConditional("index/head.sync", v1, null))
        assertNull(adapter.putConditional("index/head.sync", "x".toByteArray(), null))
        assertNull(adapter.putConditional("index/head.sync", v2, sha256Hex("stale".toByteArray())))
        assertArrayEquals(v1, adapter.get("index/head.sync")!!.bytes)
        assertEquals(sha256Hex(v2), adapter.putConditional("index/head.sync", v2, sha256Hex(v1)))
        assertNull(adapter.putConditional("index/head.sync", v1, sha256Hex(v1)))
        assertArrayEquals(v2, adapter.get("index/head.sync")!!.bytes)

        assertTrue(adapter.delete("changes/b.sync"))
        assertNull(adapter.get("changes/b.sync"))
        assertFalse(adapter.delete("changes/b.sync"))
        assertTrue(adapter.putIfAbsent("changes/b.sync", "b2".toByteArray()))

        for (key in listOf("", "/abs", "changes/../escape", "changes//a.sync")) {
            assertThrows(IllegalArgumentException::class.java) {
                adapter.putIfAbsent(key, "x".toByteArray())
            }
            assertThrows(IllegalArgumentException::class.java) { adapter.get(key) }
        }
    }

    @Test
    fun s3FirstMergeAndCompressedIndex() {
        val cloud = s3Adapter()
        cloud.probeCapabilities()
        verifyFirstMerge78(cloud)
    }

    @Test
    fun s3ContractAgainstMock() = runNetworkContract(s3Adapter())

    @Test
    fun webDavContractAgainstMock() = runNetworkContract(davAdapter())

    // ---- S3 专属 ----

    @Test
    fun s3ProbeDeclaresFullCapabilities() {
        val adapter = s3Adapter()
        assertFalse("探测前不得声明条件写", adapter.capabilities.conditionalWrite)
        val caps = adapter.probeCapabilities()
        assertTrue(caps.conditionalWrite)
        assertTrue(caps.consistentList)
        assertTrue(caps.rangeRead)
        assertTrue(caps.supportsMultiDeviceWrite())
        // 探针对象已清理。
        assertTrue(adapter.list("daytrace-probe/").isEmpty())
    }

    @Test
    fun s3ProbeRejectsMultiWriteWhenConditionalsIgnored() {
        assumeReachable()
        control("action=ignore_conditionals&value=1")
        val adapter = s3Adapter()
        val caps = adapter.probeCapabilities()
        assertFalse("服务端忽略条件头时不得声明条件写", caps.conditionalWrite)
        assertFalse(caps.supportsMultiDeviceWrite())
        assertThrows(SyncException.Capability::class.java) { caps.requireMultiDeviceWrite() }
    }

    @Test
    fun s3MultipartUploadAndConditionalCreate() {
        val adapter = s3Adapter(
            multipartThresholdBytes = 64L * 1024,
            partSizeBytes = 64L * 1024
        )
        val body = ByteArray(150 * 1024) { (it % 251).toByte() }
        assertTrue(adapter.putIfAbsent("blobs/big", body))
        assertFalse(adapter.putIfAbsent("blobs/big", ByteArray(150 * 1024)))
        assertArrayEquals(body, adapter.get("blobs/big")!!.bytes)
        assertEquals(sha256Hex(body), adapter.head("blobs/big")!!.etag)
        val updated = ByteArray(140 * 1024) { (it % 241).toByte() }
        assertEquals(
            sha256Hex(updated),
            adapter.putConditional("blobs/big", updated, sha256Hex(body))
        )
        assertArrayEquals(updated, adapter.get("blobs/big")!!.bytes)
    }

    @Test
    fun s3RangeDownloadAndIgnoredRangeDegradation() {
        val adapter = s3Adapter()
        adapter.putIfAbsent("blobs/data", "0123456789abcdef".toByteArray())
        assertArrayEquals("3456".toByteArray(), adapter.getRange("blobs/data", 3, 4))
        assertTrue(adapter.capabilities.rangeRead)
        assertEquals(0, adapter.getRange("blobs/data", 100, 4)!!.size)
        assertNull(adapter.getRange("blobs/none", 0, 4))
        control("action=ignore_range&value=1")
        assertArrayEquals("89ab".toByteArray(), adapter.getRange("blobs/data", 8, 4))
        assertFalse("服务端忽略 Range 时须如实降级", adapter.capabilities.rangeRead)
    }

    @Test
    fun s3RetryOnTransientAndPermanentOnBadCredentials() {
        val adapter = s3Adapter()
        control("action=fail_next&count=2&status=503&path_contains=changes")
        assertTrue(adapter.putIfAbsent("changes/retry.sync", "r".toByteArray()))
        control("action=fail_next&count=1&status=429&path_contains=changes")
        assertArrayEquals("r".toByteArray(), adapter.get("changes/retry.sync")!!.bytes)
        // 凭据错误：403 → Permanent，不做无意义重试。
        assertThrows(SyncException.Permanent::class.java) {
            s3Adapter(secret = "wrong-secret").get("changes/retry.sync")
        }
    }

    @Test
    fun s3CorruptedObjectRaisesIntegrity() {
        val adapter = s3Adapter()
        adapter.putIfAbsent("changes/a.sync", "good-bytes".toByteArray())
        control(
            "action=corrupt&store=s3&key=" +
                encode("testbucket/daytrace/v1/changes/a.sync")
        )
        assertThrows(SyncException.Integrity::class.java) {
            adapter.get("changes/a.sync")
        }
    }

    @Test
    fun s3DroppedResponseConvergesViaConditionalRetry() {
        val adapter = s3Adapter()
        // putIfAbsent 响应丢失：重试撞 412 返回 false，内容已正确落盘，
        // 引擎读回校验即可确认（false 不是失败）。
        control("action=drop_next_write")
        val body = "dropped".toByteArray()
        assertFalse(adapter.putIfAbsent("changes/drop.sync", body))
        assertArrayEquals(body, adapter.get("changes/drop.sync")!!.bytes)
        // putConditional 响应丢失：重试 412 后读回发现已是目标内容，幂等成功。
        val v2 = "dropped-v2".toByteArray()
        control("action=drop_next_write")
        assertEquals(
            sha256Hex(v2),
            adapter.putConditional("changes/drop.sync", v2, sha256Hex(body))
        )
        assertArrayEquals(v2, adapter.get("changes/drop.sync")!!.bytes)
    }

    // ---- WebDAV 专属 ----

    @Test
    fun webDavProbeDeclaresFullCapabilities() {
        val adapter = davAdapter()
        assertFalse(adapter.capabilities.conditionalWrite)
        // 探测前不得声明原子写：能力只能实测，人工声明一律忽略。
        assertFalse(adapter.capabilities.atomicWrite)
        val caps = adapter.probeCapabilities()
        assertTrue(caps.conditionalWrite)
        assertTrue(caps.consistentList)
        assertTrue(caps.rangeRead)
        // 与 S3/OneDrive 同口径：条件创建+条件更新实测通过即声明
        // 原子写，WebDAV 不再被无条件挡在同步门外。
        assertTrue(caps.atomicWrite)
        assertTrue(caps.supportsMultiDeviceWrite())
        SyncChannels.requireWritable(caps)
        assertTrue(adapter.list("daytrace-probe/").isEmpty())
        assertFalse(WebDavConfig::class.java.declaredFields.any { it.name.startsWith("assume") })
        assertFalse(S3Config::class.java.declaredFields.any { it.name.startsWith("assume") })
    }

    @Test
    fun webDavProbeRejectsMultiWriteWhenConditionalsIgnored() {
        assumeReachable()
        control("action=ignore_conditionals&value=1")
        val adapter = davAdapter()
        val caps = adapter.probeCapabilities()
        assertFalse(caps.conditionalWrite)
        assertFalse(caps.supportsMultiDeviceWrite())
        // 安全能力失败不得降级到先查后写。
        assertThrows(SyncException.Capability::class.java) {
            adapter.putIfAbsent("changes/a.sync", "a".toByteArray())
        }
        assertNull(adapter.get("changes/a.sync"))
    }

    @Test
    fun webDavMoveCreateStrategyWhenIfNoneMatchIgnored() {
        assumeReachable()
        control("action=ignore_if_none_match&value=1")
        val adapter = davAdapter()
        val caps = adapter.probeCapabilities()
        // If-None-Match 被忽略，但 MOVE Overwrite:F + If-Match 可用，
        // 条件写仍成立，创建走 MOVE 策略。
        assertTrue(caps.conditionalWrite)
        assertTrue(adapter.putIfAbsent("changes/a.sync", "a".toByteArray()))
        assertFalse(adapter.putIfAbsent("changes/a.sync", "b".toByteArray()))
        assertArrayEquals("a".toByteArray(), adapter.get("changes/a.sync")!!.bytes)
        // MOVE 临时对象无残留。
        assertEquals(
            listOf("changes/a.sync"),
            adapter.list("changes/").map { it.key }
        )
    }

    @Test
    fun webDavNestedListRangeRetryAndAuth() {
        val adapter = davAdapter()
        adapter.putIfAbsent("changes/2026/01/a.sync", "a".toByteArray())
        adapter.putIfAbsent("changes/2026/02/b.sync", "b".toByteArray())
        adapter.putIfAbsent("blobs/data", "0123456789".toByteArray())
        assertEquals(
            listOf("changes/2026/01/a.sync", "changes/2026/02/b.sync"),
            adapter.list("changes/").map { it.key }
        )
        assertArrayEquals("234".toByteArray(), adapter.getRange("blobs/data", 2, 3))
        control("action=fail_next&count=2&status=503&path_contains=blobs")
        assertArrayEquals("0123456789".toByteArray(), adapter.get("blobs/data")!!.bytes)
        assertThrows(SyncException.Permanent::class.java) {
            davAdapter(password = "wrong").get("blobs/data")
        }
    }

    @Test
    fun webDavCorruptionDetectableViaStoredSha() {
        val adapter = davAdapter()
        val body = "good-bytes".toByteArray()
        adapter.putIfAbsent("changes/a.sync", body)
        control("action=corrupt&store=dav&key=" + encode("daytrace/changes/a.sync"))
        val stored = adapter.get("changes/a.sync")!!
        assertFalse(stored.bytes.contentEquals(body))
        // 死属性中的原始 SHA 与损坏内容摘要不符，引擎据此隔离；
        // WebDAV GET 本身无完整性头，适配器不假装能发现损坏。
        assertEquals(sha256Hex(body), adapter.head("changes/a.sync")!!.etag)
        assertFalse(adapter.head("changes/a.sync")!!.etag == stored.etag)
    }

    @Test
    fun webDavCreatesMissingPrefixCollections() {
        // 回归：前缀集合不存在时 MKCOL 返回 409，旧实现递归补建
        // 同一目录直至 StackOverflowError。须自顶向下迭代创建
        // 前缀的每一级（含嵌套前缀）与逻辑父目录。
        val adapter = davAdapter(prefix = "daytrace/nested")
        assertTrue(adapter.putIfAbsent("changes/a.sync", "a".toByteArray()))
        assertArrayEquals("a".toByteArray(), adapter.get("changes/a.sync")!!.bytes)
        assertEquals(
            listOf("changes/a.sync"),
            adapter.list("changes/").map { it.key }
        )
    }

    @Test
    fun s3ProbeCreatesMissingBucket() {
        // 找不到就自动新建：桶不存在时探针先建桶再验证条件写。
        val adapter = s3Adapter(bucket = "daytrace-new-bucket")
        val caps = adapter.probeCapabilities()
        assertTrue(caps.supportsMultiDeviceWrite())
        assertTrue(adapter.putIfAbsent("changes/a.sync", "a".toByteArray()))
        assertArrayEquals("a".toByteArray(), adapter.get("changes/a.sync")!!.bytes)
    }

    @Test
    fun webDavProbeCreatesMissingBaseCollection() {
        // 找不到就自动新建：baseUrl 文件夹不存在时逐级 MKCOL 建好。
        val adapter = davAdapter(basePath = "/dav/myfolder")
        val caps = adapter.probeCapabilities()
        assertTrue(caps.supportsMultiDeviceWrite())
        assertTrue(adapter.putIfAbsent("changes/a.sync", "a".toByteArray()))
        assertArrayEquals("a".toByteArray(), adapter.get("changes/a.sync")!!.bytes)
    }

    @Test
    fun webDavRestoredProbeCapabilitiesAllowWrites() {
        // 探针缓存恢复后不重探也能写（增量同步快），策略一并恢复。
        val probed = davAdapter()
        val caps = probed.probeCapabilities()
        val (strategy, deadProps) = probed.probeState
        val restored = davAdapter()
        restored.restoreCapabilities(caps, strategy, deadProps)
        assertTrue(restored.putIfAbsent("changes/a.sync", "a".toByteArray()))
        assertFalse(restored.putIfAbsent("changes/a.sync", "b".toByteArray()))
        assertArrayEquals("a".toByteArray(), restored.get("changes/a.sync")!!.bytes)
    }

    @Test
    fun s3ConditionalGetReusesCacheOn304AndInvalidatesOnWrite() {
        val adapter = s3Adapter()
        val v1 = "index-v1".toByteArray()
        val v2 = "index-v2".toByteArray()
        assertEquals(
            sha256Hex(v1),
            adapter.putConditional("index/head.sync", v1, null)
        )
        assertArrayEquals(v1, adapter.get("index/head.sync")!!.bytes)
        // 第二次走 If-None-Match，mock 回 304 复用缓存字节。
        assertArrayEquals(v1, adapter.get("index/head.sync")!!.bytes)
        // 本机写入后缓存失效，读到新内容不被旧 etag 挡住。
        assertEquals(
            sha256Hex(v2),
            adapter.putConditional("index/head.sync", v2, sha256Hex(v1))
        )
        assertArrayEquals(v2, adapter.get("index/head.sync")!!.bytes)
        assertArrayEquals(v2, adapter.get("index/head.sync")!!.bytes)
        assertTrue(adapter.delete("index/head.sync"))
        assertNull(adapter.get("index/head.sync"))
    }

    @Test
    fun webDavConditionalGetReusesCacheOn304AndInvalidatesOnWrite() {
        val adapter = davAdapter()
        val v1 = "index-v1".toByteArray()
        val v2 = "index-v2".toByteArray()
        assertEquals(
            sha256Hex(v1),
            adapter.putConditional("index/head.sync", v1, null)
        )
        assertArrayEquals(v1, adapter.get("index/head.sync")!!.bytes)
        assertArrayEquals(v1, adapter.get("index/head.sync")!!.bytes)
        assertEquals(
            sha256Hex(v2),
            adapter.putConditional("index/head.sync", v2, sha256Hex(v1))
        )
        assertArrayEquals(v2, adapter.get("index/head.sync")!!.bytes)
        assertArrayEquals(v2, adapter.get("index/head.sync")!!.bytes)
        assertTrue(adapter.delete("index/head.sync"))
        assertNull(adapter.get("index/head.sync"))
    }

    @Test
    fun webDavDroppedResponseConverges() {
        val adapter = davAdapter()
        val body = "dropped".toByteArray()
        control("action=drop_next_write")
        // 首次 PUT 已落盘但响应丢失；适配器重试撞 If-None-Match 412，
        // 返回 false，读回校验确认内容正确。
        assertFalse(adapter.putIfAbsent("changes/drop.sync", body))
        assertArrayEquals(body, adapter.get("changes/drop.sync")!!.bytes)
    }
}
