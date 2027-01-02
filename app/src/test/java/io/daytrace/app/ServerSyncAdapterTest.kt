package io.daytrace.app

import io.daytrace.app.sync.ServerSyncAdapter
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.sha256Hex
import org.junit.AfterClass
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.ServerSocket
import java.net.URL
import java.nio.file.Files

/**
 * 自建服务端适配器 JVM 联调测试：真实拉起仓库 `server/daytrace_server.py`
 * （Python 标准库，127.0.0.1 随机端口、临时数据目录），经真实 HTTP
 * 跑通登录登记、建空间、不可变对象契约、条件写、撤销与越权。
 *
 * 启动方式：`./gradlew :app:testDebugUnitTest --tests "*ServerSyncAdapterTest*"`
 * 前置：PATH 中有 python3（或环境变量 DAYTRACE_TEST_PYTHON 指定）。
 * 缺 python3 或找不到 server/ 时整类跳过（Assume），不伪造通过。
 */
class ServerSyncAdapterTest {

    @Test
    fun fullContractOverRealHttp() {
        // 版本/能力兼容检查。
        val meta = ServerSyncAdapter.fetchMeta(baseUrl)
        assertEquals(1, meta.apiVersion)
        assertTrue(meta.conditionalWrite)

        // 错误密码永久失败，且异常不含密码。
        val loginError = assertThrows(SyncException.Permanent::class.java) {
            ServerSyncAdapter.login(baseUrl, "admin", "wrong-password", "测试机")
        }
        assertFalse(loginError.message!!.contains("wrong-password"))

        val login = ServerSyncAdapter.login(baseUrl, "admin", ADMIN_PW, "测试机")
        assertFalse(login.toString().contains(login.token))

        val space = ServerSyncAdapter.createSpace(baseUrl, login.token, "联调空间")
        assertTrue(
            ServerSyncAdapter.listSpaces(baseUrl, login.token)
                .any { it.spaceId == space.spaceId }
        )

        val adapter = ServerSyncAdapter(
            baseUrl, login.token, space.spaceId, deviceId = login.deviceId
        )
        assertFalse(adapter.toString().contains(login.token))
        assertTrue(adapter.capabilities.supportsMultiDeviceWrite())
        adapter.checkServerCompatibility()
        assertEquals("admin", adapter.verifySession().username)

        // 空适配器语义。
        assertNull(adapter.get("changes/none.sync"))
        assertNull(adapter.head("changes/none.sync"))
        assertFalse(adapter.delete("changes/none.sync"))
        assertTrue(adapter.list("changes/").isEmpty())

        // putIfAbsent 首次成功、重复不覆盖。
        val first = "first-bytes".toByteArray()
        assertTrue(adapter.putIfAbsent("changes/a.sync", first))
        assertFalse(adapter.putIfAbsent("changes/a.sync", "other".toByteArray()))
        assertArrayEquals(first, adapter.get("changes/a.sync")!!.bytes)
        val head = adapter.head("changes/a.sync")!!
        assertEquals(sha256Hex(first), head.etag)
        assertEquals(first.size.toLong(), head.sizeBytes)

        // 空对象可存取（Content-Length: 0 路径）。
        assertTrue(adapter.putIfAbsent("blobs/empty", ByteArray(0)))
        assertEquals(0, adapter.get("blobs/empty")!!.bytes.size)

        // list 前缀 + 分页游标。
        adapter.putIfAbsent("changes/c.sync", "c".toByteArray())
        adapter.putIfAbsent("changes/b.sync", "b".toByteArray())
        assertEquals(
            listOf("changes/a.sync", "changes/b.sync", "changes/c.sync"),
            adapter.list("changes/").map { it.key }
        )
        val page1 = adapter.listPage("changes/", null, 2)
        assertEquals("changes/b.sync", page1.nextCursor)
        val page2 = adapter.listPage("changes/", page1.nextCursor, 2)
        assertEquals(listOf("changes/c.sync"), page2.metas.map { it.key })
        assertNull(page2.nextCursor)

        // putConditional CAS：期望不存在、etag 匹配、陈旧 etag 失败。
        val v1 = "index-v1".toByteArray()
        assertEquals(sha256Hex(v1), adapter.putConditional("index/head.sync", v1, null))
        assertNull(adapter.putConditional("index/head.sync", "x".toByteArray(), null))
        assertNull(
            adapter.putConditional(
                "index/head.sync", "bad".toByteArray(),
                sha256Hex("stale".toByteArray())
            )
        )
        val v2 = "index-v2".toByteArray()
        assertEquals(sha256Hex(v2), adapter.putConditional("index/head.sync", v2, sha256Hex(v1)))
        assertNull(adapter.putConditional("index/head.sync", v1, sha256Hex(v1)))

        // delete 后可重新写入。
        assertTrue(adapter.delete("changes/b.sync"))
        assertFalse(adapter.delete("changes/b.sync"))
        assertTrue(adapter.putIfAbsent("changes/b.sync", "b2".toByteArray()))

        // 非法键本地即拒绝，不发请求。
        assertThrows(IllegalArgumentException::class.java) {
            adapter.putIfAbsent("changes/../escape", "x".toByteArray())
        }
        // 超上限本地即拒绝。
        val small = ServerSyncAdapter(
            baseUrl, login.token, space.spaceId, maxObjectBytes = 4
        )
        assertThrows(SyncException.Permanent::class.java) {
            small.putIfAbsent("blobs/too-big", ByteArray(5))
        }
    }

    @Test
    fun revokedTokenAndCrossSpaceArePermanent() {
        val admin = ServerSyncAdapter.login(baseUrl, "admin", ADMIN_PW, "管理员机")
        val space = ServerSyncAdapter.createSpace(baseUrl, admin.token, "隔离空间")
        val adapter = ServerSyncAdapter(baseUrl, admin.token, space.spaceId)
        adapter.putIfAbsent("changes/secret.sync", "ciphertext".toByteArray())

        // 管理员建普通用户 alice（走原始 HTTP，适配器不暴露建用户 API）。
        rawRequest(
            "POST", "/v1/admin/users", admin.token,
            """{"username":"alice","password":"$USER_PW"}"""
        )
        val alice = ServerSyncAdapter.login(baseUrl, "alice", USER_PW, "alice 机")
        // alice 用管理员的 spaceId：服务端对越权与不存在同返 404，
        // get 按契约返回 null 不泄露内容；list/verifySession 永久失败。
        val cross = ServerSyncAdapter(baseUrl, alice.token, space.spaceId)
        assertNull(cross.get("changes/secret.sync"))
        assertNull(cross.head("changes/secret.sync"))
        val crossError = assertThrows(SyncException.Permanent::class.java) {
            cross.list("changes/")
        }
        assertFalse(crossError.message!!.contains(alice.token))
        assertThrows(SyncException.Permanent::class.java) { cross.verifySession() }

        // 伪造令牌永久失败。
        val forged = ServerSyncAdapter(baseUrl, "forged-token", space.spaceId)
        assertThrows(SyncException.Permanent::class.java) {
            forged.get("changes/secret.sync")
        }

        // 撤销 alice 设备后其令牌立即失效；管理员不受影响。
        val aliceSpace = ServerSyncAdapter.createSpace(baseUrl, alice.token, "alice 空间")
        ServerSyncAdapter.revokeDevice(baseUrl, alice.token, alice.deviceId)
        val revoked = ServerSyncAdapter(baseUrl, alice.token, aliceSpace.spaceId)
        assertThrows(SyncException.Permanent::class.java) {
            revoked.list("changes/")
        }
        assertArrayEquals(
            "ciphertext".toByteArray(),
            adapter.get("changes/secret.sync")!!.bytes
        )

        // 登出撤销当前令牌。
        val session = ServerSyncAdapter.login(baseUrl, "admin", ADMIN_PW, "临时机")
        val temp = ServerSyncAdapter(baseUrl, session.token, space.spaceId)
        temp.revokeCurrentDevice()
        assertThrows(SyncException.Permanent::class.java) { temp.verifySession() }
    }

    @Test
    fun insecureHttpRejectedByDefault() {
        assertThrows(IllegalArgumentException::class.java) {
            ServerSyncAdapter("http://sync.example.com", "token", "a".repeat(32))
        }
        // HTTPS 与本机回环 HTTP 可构造（不发请求）。
        ServerSyncAdapter("https://sync.example.com/", "token", "a".repeat(32))
        ServerSyncAdapter("http://127.0.0.1:8787", "token", "a".repeat(32))
        // 旧版人工覆盖也不能对局域网发送明文凭据。
        assertThrows(IllegalArgumentException::class.java) {
            ServerSyncAdapter(
                "http://192.168.1.10:8787", "token", "a".repeat(32),
                allowInsecureHttp = true
            )
        }
        // 地址内嵌凭据拒绝。
        assertThrows(IllegalArgumentException::class.java) {
            ServerSyncAdapter("https://user:pass@sync.example.com", "token", "a".repeat(32))
        }
    }

    private fun rawRequest(method: String, path: String, token: String, json: String) {
        val conn = URL(baseUrl + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.setRequestProperty("Authorization", "Bearer $token")
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(json.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            assertTrue("原始请求 $method $path 应成功，实际 $status", status in 200..299)
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val ADMIN_PW = "admin-password-123"
        private const val USER_PW = "user-password-456"

        private var process: Process? = null
        private var dataDir: File? = null
        private lateinit var baseUrl: String

        @BeforeClass
        @JvmStatic
        fun startPythonServer() {
            val serverScript = locateServerScript()
            val python = System.getenv("DAYTRACE_TEST_PYTHON") ?: "python3"
            assumeTrue(
                "找不到 server/daytrace_server.py，跳过联调测试",
                serverScript != null
            )
            val pythonOk = try {
                ProcessBuilder(python, "--version")
                    .redirectErrorStream(true).start().waitFor() == 0
            } catch (_: Exception) {
                false
            }
            assumeTrue("无可用 python3，跳过联调测试", pythonOk)

            val port = ServerSocket(0).use { it.localPort }
            baseUrl = "http://127.0.0.1:$port"
            dataDir = Files.createTempDirectory("daytrace-server-test").toFile()
            val builder = ProcessBuilder(
                python, serverScript!!.absolutePath,
                "--data-dir", dataDir!!.absolutePath,
                "serve", "--host", "127.0.0.1", "--port", port.toString()
            )
            builder.environment()["DAYTRACE_ADMIN_USERNAME"] = "admin"
            builder.environment()["DAYTRACE_ADMIN_PASSWORD"] = ADMIN_PW
            builder.environment()["DAYTRACE_PBKDF2_ITERATIONS"] = "100000"
            builder.redirectErrorStream(true)
            builder.redirectOutput(
                File(dataDir, "server.log")
            )
            process = builder.start()

            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline) {
                if (!process!!.isAlive) break
                try {
                    val conn = URL("$baseUrl/healthz")
                        .openConnection() as HttpURLConnection
                    conn.connectTimeout = 1_000
                    conn.readTimeout = 1_000
                    if (conn.responseCode == 200) {
                        conn.disconnect()
                        return
                    }
                    conn.disconnect()
                } catch (_: Exception) {
                    Thread.sleep(200)
                }
            }
            val log = File(dataDir, "server.log")
                .takeIf { it.exists() }?.readText().orEmpty()
            throw AssertionError("python 服务端未能在 20s 内就绪，日志:\n$log")
        }

        @AfterClass
        @JvmStatic
        fun stopPythonServer() {
            process?.destroy()
            process?.waitFor()
            process = null
            dataDir?.deleteRecursively()
            dataDir = null
        }

        private fun locateServerScript(): File? {
            var dir: File? = File(System.getProperty("user.dir")).absoluteFile
            repeat(8) {
                val candidate = File(dir, "server/daytrace_server.py")
                if (candidate.isFile) return candidate
                dir = dir?.parentFile ?: return null
            }
            return null
        }
    }
}
