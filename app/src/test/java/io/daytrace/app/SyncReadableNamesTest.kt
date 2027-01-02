package io.daytrace.app

import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.HttpSyncResult
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.ObjectMeta
import io.daytrace.app.sync.S3Config
import io.daytrace.app.sync.S3SyncAdapter
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncCodec
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndexCodec
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.VersionVector
import io.daytrace.app.sync.SyncChange
import io.daytrace.app.sync.EntityKind
import io.daytrace.app.sync.sha256Hex
import io.daytrace.app.sync.sniffPhotoExtension
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * 网盘可读命名（0.2.12）单测：魔数嗅探、.md 编解码与旧格式兼容、
 * 旧无后缀文件迁移（复制校验后删旧、失败保留）、回退读取、
 * 无变化不 list、S3 条件冲突 409 不退避重试。合成数据、内存适配器。
 */
class SyncReadableNamesTest {

    private fun entry(text: String, photos: List<String> = emptyList()) =
        EntryPayload(
            text = text, epochMilli = 1_700_000_000_000L,
            zoneId = "Asia/Shanghai", photoHashes = photos
        )

    private fun pngPhoto(): ByteArray =
        byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A
        ) + "synthetic-png-body".toByteArray()

    @Test
    fun sniffPhotoExtensionByMagic() {
        assertEquals("jpg", sniffPhotoExtension(byteArrayOf(-1, -40, -1, 0)))
        assertEquals("png", sniffPhotoExtension(pngPhoto()))
        assertEquals("gif", sniffPhotoExtension("GIF89a....".toByteArray()))
        assertEquals(
            "webp",
            sniffPhotoExtension("RIFF\u0000\u0000\u0000\u0000WEBP".toByteArray())
        )
        assertEquals(
            "heic",
            sniffPhotoExtension(
                byteArrayOf(0, 0, 0, 24) + "ftypheic".toByteArray()
            )
        )
        assertEquals("jpg", sniffPhotoExtension("unknown".toByteArray()))
        assertEquals("jpg", sniffPhotoExtension(ByteArray(0)))
        assertEquals("jpg", sniffPhotoExtension(byteArrayOf(-1)))
    }

    @Test
    fun markdownRoundTripAndLegacyDecode() {
        val hash = "a".repeat(64)
        val change = SyncChange(
            changeId = "c1", entityId = "e1", kind = EntityKind.ENTRY,
            deviceId = "device-a",
            vector = VersionVector.of("device-a" to 1L),
            // 正文含同名注释也不能盖掉末尾权威 codec
            payload = entry("正文第一行\n<!-- daytrace-sync\n假的\n-->", listOf(hash)),
            wallTimeEpochMilli = 1_700_000_000_000L
        )
        val markdown = SyncCodec.encodeChangeMarkdown(
            change, mapOf(hash to "$hash.png")
        )
        assertTrue(markdown.startsWith("# 2023-11-15 日记"))
        assertTrue(markdown.contains("正文第一行"))
        assertTrue(markdown.contains("![照片](../blobs/$hash.png)"))
        assertEquals(change, SyncCodec.decodeChange(markdown))
        // 旧 codec 文本照常解
        assertEquals(change, SyncCodec.decodeChange(SyncCodec.encodeChange(change)))
        // 内嵌 codec 摘要与旧对象摘要一致（迁移不改索引的依据）
        assertEquals(
            sha256Hex(SyncCodec.encodeChange(change)),
            sha256Hex(SyncCodec.embeddedChangeCodec(markdown)!!)
        )
        // 非日记载荷只有注释 codec
        val stamp = change.copy(
            changeId = "c2", entityId = "2023-11-15", kind = EntityKind.STAMP,
            payload = StampPayload("2023-11-15", "stamp-1")
        )
        val stampMd = SyncCodec.encodeChangeMarkdown(stamp)
        assertTrue(stampMd.startsWith("<!-- daytrace-sync"))
        assertEquals(stamp, SyncCodec.decodeChange(stampMd))
        // 篡改内嵌 codec 校验和必须失败
        try {
            SyncCodec.decodeChange(markdown.replace("protocol=1", "protocol=1 "))
            fail("篡改后应校验失败")
        } catch (_: SyncException.Integrity) {
            // expected
        }
    }

    @Test
    fun readableNamesEndToEnd() {
        val remote = MemoryAdapter()
        val a = SyncReplica.inMemory("device-a")
        val photo = pngPhoto()
        val hash = a.putBlob(photo)
        a.upsertEntry("e1", entry("带图日记", listOf(hash)))
        assertTrue(SyncEngine(a).sync(remote).succeeded)

        assertArrayEquals(photo, remote.get(SyncEngine.blobKey(hash, "png"))!!.bytes)
        assertNull(remote.get(SyncEngine.blobKey(hash)))
        val changeKeys = remote.list(SyncEngine.CHANGE_PREFIX).map { it.key }
        assertEquals(1, changeKeys.size)
        assertTrue(changeKeys.single().endsWith(".md"))
        val markdown = String(remote.get(changeKeys.single())!!.bytes, Charsets.UTF_8)
        assertTrue(markdown.contains("带图日记"))
        assertTrue(markdown.contains("../blobs/$hash.png"))

        val b = SyncReplica.inMemory("device-b")
        assertTrue(SyncEngine(b).sync(remote).succeeded)
        assertEquals(
            "带图日记",
            (b.record("e1")?.payload as? EntryPayload)?.text
        )
        assertArrayEquals(photo, b.getBlob(hash))
    }

    /**
     * 把新格式远端改回旧式布局（照片无后缀、变更 .sync、索引
     * 登记旧摘要与旧 objectId），模拟 0.2.11 之前的网盘数据。
     */
    private fun downgradeToLegacy(remote: MemoryAdapter, hash: String) {
        val photo = remote.get(SyncEngine.blobKey(hash, "png"))!!.bytes
        remote.delete(SyncEngine.blobKey(hash, "png"))
        remote.putIfAbsent(SyncEngine.blobKey(hash), photo)
        val mdKey = remote.list(SyncEngine.CHANGE_PREFIX).single().key
        val codec = SyncCodec.embeddedChangeCodec(
            String(remote.get(mdKey)!!.bytes, Charsets.UTF_8)
        )!!
        val changeId = mdKey.removePrefix(SyncEngine.CHANGE_PREFIX)
            .removeSuffix(".md")
        remote.delete(mdKey)
        remote.putIfAbsent(
            SyncEngine.changeKey(changeId), codec.toByteArray(Charsets.UTF_8)
        )
        val indexBytes = remote.get(SyncEngine.INDEX_KEY)!!.bytes
        val index = SyncIndexCodec.decodeIndex(
            String(indexBytes, Charsets.UTF_8)
        )
        val legacy = index.copy(
            generation = index.generation + 1,
            parentDigest = index.plainDigest,
            entries = index.entries.map { entry ->
                entry.copy(
                    objectDigest = sha256Hex(codec),
                    blobs = entry.blobs.map { it.copy(objectId = hash) }
                )
            }
        )
        assertTrue(
            remote.putConditional(
                SyncEngine.INDEX_KEY,
                SyncIndexCodec.encodeIndex(legacy).toByteArray(Charsets.UTF_8),
                sha256Hex(indexBytes)
            ) != null
        )
    }

    private fun legacyRemote(): Pair<MemoryAdapter, String> {
        val remote = MemoryAdapter()
        val a = SyncReplica.inMemory("device-a")
        val hash = a.putBlob(pngPhoto())
        a.upsertEntry("e1", entry("旧日记", listOf(hash)))
        assertTrue(SyncEngine(a).sync(remote).succeeded)
        downgradeToLegacy(remote, hash)
        return remote to hash
    }

    /** 只数 list 次数的包装（无变化秒过证据）。 */
    private class ListCountingAdapter(
        private val delegate: SyncAdapter
    ) : SyncAdapter by delegate {
        val lists = AtomicInteger(0)
        override fun list(prefix: String): List<ObjectMeta> =
            delegate.list(prefix).also { lists.incrementAndGet() }
    }

    @Test
    fun legacyFilesMigrateAndNewDeviceReadsMigrated() {
        val (remote, hash) = legacyRemote()
        // 只读拉取走回退读取（.sync + 无后缀照片），不迁移
        val reader = SyncReplica.inMemory("device-reader")
        assertTrue(SyncEngine(reader).pull(remote).succeeded)
        assertEquals(
            "旧日记",
            (reader.record("e1")?.payload as? EntryPayload)?.text
        )
        assertArrayEquals(pngPhoto(), reader.getBlob(hash))
        assertTrue(remote.get(SyncEngine.blobKey(hash)) != null)

        // 完整同步成功后迁移：新键在、旧键删、内容不变
        val b = SyncReplica.inMemory("device-b")
        val counting = ListCountingAdapter(remote)
        assertTrue(SyncEngine(b).sync(counting).succeeded)
        assertArrayEquals(
            pngPhoto(), remote.get(SyncEngine.blobKey(hash, "png"))!!.bytes
        )
        assertNull(remote.get(SyncEngine.blobKey(hash)))
        val changeKeys = remote.list(SyncEngine.CHANGE_PREFIX).map { it.key }
        assertEquals(1, changeKeys.size)
        assertTrue(changeKeys.single().endsWith(".md"))
        val markdown = String(
            remote.get(changeKeys.single())!!.bytes, Charsets.UTF_8
        )
        assertTrue(markdown.contains("旧日记"))
        assertTrue(markdown.contains("../blobs/$hash.png"))

        // 无变化再同步：标记命中，零 list
        counting.lists.set(0)
        assertTrue(SyncEngine(b).sync(counting).succeeded)
        assertEquals(0, counting.lists.get())

        // 新设备读迁移后数据：索引仍登记旧摘要，靠内嵌 codec 等价
        // 校验 + 照片扩展名回退，数据完整
        val c = SyncReplica.inMemory("device-c")
        assertTrue(SyncEngine(c).sync(remote).succeeded)
        assertEquals(
            "旧日记",
            (c.record("e1")?.payload as? EntryPayload)?.text
        )
        assertArrayEquals(pngPhoto(), c.getBlob(hash))
    }

    /** 指定键删除失败的包装（迁移失败保留旧文件）。 */
    private class FailDeleteAdapter(
        private val delegate: SyncAdapter,
        private val failKey: String
    ) : SyncAdapter by delegate {
        @Volatile var armed = true
        override fun delete(key: String): Boolean {
            if (armed && key == failKey) {
                throw SyncException.Transient("模拟删除失败")
            }
            return delegate.delete(key)
        }
    }

    @Test
    fun migrationFailureKeepsOldFileAndRetries() {
        val (remote, hash) = legacyRemote()
        val flaky = FailDeleteAdapter(remote, SyncEngine.blobKey(hash))
        val b = SyncReplica.inMemory("device-b")
        // 同步本身成功，迁移失败不阻断、不丢旧文件
        val report = SyncEngine(b).sync(flaky)
        assertTrue(report.succeeded)
        assertTrue(remote.get(SyncEngine.blobKey(hash)) != null)
        assertEquals(
            "旧日记",
            (b.record("e1")?.payload as? EntryPayload)?.text
        )
        // 故障恢复后下轮重试完成迁移并清理旧文件
        flaky.armed = false
        assertTrue(SyncEngine(b).sync(flaky).succeeded)
        assertNull(remote.get(SyncEngine.blobKey(hash)))
        assertArrayEquals(
            pngPhoto(), remote.get(SyncEngine.blobKey(hash, "png"))!!.bytes
        )
        assertTrue(
            remote.list(SyncEngine.CHANGE_PREFIX)
                .all { it.key.endsWith(".md") }
        )
    }

    @Test
    fun s3ConditionalConflict409DoesNotRetry() {
        var sleeps = 0
        val client = S3SyncAdapter(
            S3Config(
                "https://s3.example.com", "us-east-1", "demo-bucket",
                "fake-access", "test-only", maxAttempts = 3,
                multipartThresholdBytes = 64L * 1024,
                partSizeBytes = 64L * 1024
            ),
            sleeper = { sleeps++ }
        )
        val objects = mutableMapOf<String, ByteArray>()
        var partBytes: ByteArray? = null
        var completeCalls = 0
        client.transport = { _, method, url, headers, body ->
            val key = url.path.trimStart('/')
            val query = url.query.orEmpty()
            fun conflict() = HttpSyncResult(
                409, emptyMap(),
                ("<Error><Code>ConditionalRequestConflict</Code></Error>")
                    .toByteArray()
            )
            when {
                method == "PUT" && "partNumber" in query -> {
                    partBytes = body
                    HttpSyncResult(200, mapOf("etag" to listOf("\"p1\"")), ByteArray(0))
                }
                method == "PUT" -> {
                    val clash = (headers["if-none-match"] == "*" &&
                        objects.containsKey(key)) ||
                        (headers["if-match"] != null &&
                            headers["if-match"] != "\"v1\"")
                    if (clash) conflict() else {
                        objects[key] = requireNotNull(body)
                        HttpSyncResult(
                            200, mapOf("etag" to listOf("\"v1\"")), ByteArray(0)
                        )
                    }
                }
                method == "POST" && "uploads" in query -> HttpSyncResult(
                    200, emptyMap(),
                    ("<InitiateMultipartUploadResult><UploadId>u1</UploadId>" +
                        "</InitiateMultipartUploadResult>").toByteArray()
                )
                method == "POST" && "uploadId" in query -> {
                    completeCalls++
                    val clash = (headers["if-none-match"] == "*" &&
                        objects.containsKey(key)) ||
                        (headers["if-match"] != null &&
                            headers["if-match"] != "\"v1\"")
                    if (clash) conflict() else {
                        objects[key] = requireNotNull(partBytes)
                        HttpSyncResult(200, emptyMap(), ByteArray(0))
                    }
                }
                method == "DELETE" && "uploadId" in query ->
                    HttpSyncResult(204, emptyMap(), ByteArray(0))
                method == "DELETE" -> {
                    objects.remove(key)
                    HttpSyncResult(204, emptyMap(), ByteArray(0))
                }
                method == "GET" -> objects[key]?.let {
                    HttpSyncResult(200, emptyMap(), it)
                } ?: HttpSyncResult(404, emptyMap(), ByteArray(0))
                else -> HttpSyncResult(400, emptyMap(), ByteArray(0))
            }
        }
        // 小对象条件冲突：一次请求、直接判已存在、不退避
        assertTrue(client.putIfAbsent("changes/a.md", "one".toByteArray()))
        sleeps = 0
        assertFalse(client.putIfAbsent("changes/a.md", "two".toByteArray()))
        assertEquals(0, sleeps)
        assertEquals("one", String(objects.getValue("changes/a.md")))

        // 大对象 multipart 条件冲突同样一次 Complete、不退避
        val big = ByteArray(70 * 1024) { 1 }
        assertTrue(client.putIfAbsent("blobs/big.jpg", big))
        completeCalls = 0
        sleeps = 0
        assertFalse(client.putIfAbsent("blobs/big.jpg", big))
        assertEquals(1, completeCalls)
        assertEquals(0, sleeps)
    }
}
