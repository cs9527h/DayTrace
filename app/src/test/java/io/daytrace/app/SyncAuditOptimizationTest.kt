package io.daytrace.app

import io.daytrace.app.sync.Capabilities
import io.daytrace.app.sync.ConditionalObjectCache
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.HttpSyncResult
import io.daytrace.app.sync.IndexEntry
import io.daytrace.app.sync.EntityKind
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.ObjectMeta
import io.daytrace.app.sync.S3Config
import io.daytrace.app.sync.S3SyncAdapter
import io.daytrace.app.sync.StoredObject
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndex
import io.daytrace.app.sync.SyncIndexCodec
import io.daytrace.app.sync.SyncIndexCompression
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.sha256Hex
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

/**
 * 同步审计 P0/P1 优化单测：blob 批内去重、索引 gzip、
 * S3/WebDAV 条件 GET 缓存、探针缓存失效。合成数据、假传输。
 */
class SyncAuditOptimizationTest {

    private fun entry(text: String, photos: List<String> = emptyList()) =
        EntryPayload(
            text = text, epochMilli = 1_700_000_000_000L,
            zoneId = "Asia/Shanghai", photoHashes = photos
        )

    /** 只统计 blob 键操作的包装适配器。 */
    private class BlobCountingAdapter(
        private val delegate: SyncAdapter
    ) : SyncAdapter {
        val blobPuts = AtomicInteger(0)
        val blobGets = AtomicInteger(0)
        val blobHeads = AtomicInteger(0)
        fun reset() {
            blobPuts.set(0); blobGets.set(0); blobHeads.set(0)
        }
        override val capabilities: Capabilities get() = delegate.capabilities
        override fun putIfAbsent(key: String, bytes: ByteArray): Boolean {
            if (key.startsWith("blobs/")) blobPuts.incrementAndGet()
            return delegate.putIfAbsent(key, bytes)
        }
        override fun get(key: String): StoredObject? {
            if (key.startsWith("blobs/")) blobGets.incrementAndGet()
            return delegate.get(key)
        }
        override fun head(key: String): ObjectMeta? {
            if (key.startsWith("blobs/")) blobHeads.incrementAndGet()
            return delegate.head(key)
        }
        override fun list(prefix: String): List<ObjectMeta> =
            delegate.list(prefix)
        override fun delete(key: String): Boolean = delegate.delete(key)
        override fun putConditional(
            key: String, bytes: ByteArray, expectedEtag: String?
        ): String? = delegate.putConditional(key, bytes, expectedEtag)
    }

    @Test
    fun sameBlobUploadedOncePerBatchAndSkippedWhenKnown() {
        val remote = BlobCountingAdapter(MemoryAdapter())
        val replica = SyncReplica.inMemory("device-a")
        // JPEG 文件头让明文命名嗅探为 .jpg。
        val photo = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()
        ) + ByteArray(2048) { (it % 251).toByte() }
        val hash = replica.putBlob(photo)
        // 同批三条变更引用同一张照片：只传一次。
        repeat(3) { i ->
            replica.upsertEntry("e$i", entry("日记$i", listOf(hash)))
        }
        val engine = SyncEngine(replica)
        val first = engine.sync(remote)
        assertTrue(first.toString(), first.succeeded)
        assertEquals(1, remote.blobPuts.get())
        assertEquals(1, first.blobsUploaded)

        // 索引已登记该 blob：新变更引用时零 PUT/GET，
        // 只一次 HEAD 核对远端未被替换（数据安全优先）。
        remote.reset()
        replica.upsertEntry("e3", entry("日记3", listOf(hash)))
        val second = engine.sync(remote)
        assertTrue(second.toString(), second.succeeded)
        assertEquals(0, remote.blobPuts.get())
        assertEquals(1, remote.blobHeads.get())
        assertEquals(0, remote.blobGets.get())
        assertEquals(0, second.blobsUploaded)

        // 另一台设备拉取四条变更，照片本体只下载一次。
        remote.reset()
        val other = SyncReplica.inMemory("device-b")
        val pulled = SyncEngine(other).pull(remote)
        assertTrue(pulled.toString(), pulled.succeeded)
        assertEquals(1, remote.blobGets.get())
        assertArrayEquals(photo, other.getBlob(hash))
    }

    @Test
    fun indexGzipRoundTripsAndOldPlainIndexStillReadable() {
        val entries = (1..200).map { i ->
            IndexEntry(
                seq = i.toLong(), addedGeneration = 1L,
                changeId = "change-$i", entityId = "entity-$i",
                kind = EntityKind.ENTRY, tombstone = false,
                objectDigest = sha256Hex("object-$i"),
                sizeBytes = 100L + i
            )
        }
        val index = SyncIndex(
            spaceId = "space-1", protocolVersion = 1, generation = 3,
            parentDigest = sha256Hex("parent"), nextSeq = 201,
            entries = entries
        )
        val text = SyncIndexCodec.encodeIndex(index)
        val packed = SyncIndexCompression.pack(text)
        assertTrue(SyncIndexCompression.isGzip(packed))
        assertTrue(packed.size < text.toByteArray().size / 2)
        assertEquals(text, SyncIndexCompression.unpack(packed))
        assertEquals(
            index,
            SyncIndexCodec.decodeIndex(SyncIndexCompression.unpack(packed))
        )
        // 旧版未压缩索引原样可读（向后兼容）。
        assertEquals(
            text,
            SyncIndexCompression.unpack(text.toByteArray(StandardCharsets.UTF_8))
        )
        // 小索引不压缩，保持旧形态。
        val small = "DT-SYNC-INDEX 1\nspaceId=eA==\n"
        assertFalse(
            SyncIndexCompression.isGzip(SyncIndexCompression.pack(small))
        )
        // 损坏 gzip 按完整性失败隔离，不交半成品。
        val corrupt = packed.copyOf()
        corrupt[corrupt.size / 2] =
            (corrupt[corrupt.size / 2].toInt() xor 0xFF).toByte()
        assertThrows(SyncException.Integrity::class.java) {
            SyncIndexCompression.unpack(corrupt)
        }
    }

    @Test
    fun largeIndexStoredGzippedAndPullsOnOtherDevice() {
        val remote = MemoryAdapter()
        val replica = SyncReplica.inMemory("device-a")
        repeat(120) { i ->
            replica.upsertEntry("e$i", entry("日记内容编号 $i ".repeat(4)))
        }
        val report = SyncEngine(replica).sync(remote)
        assertTrue(report.toString(), report.succeeded)
        val storedIndex = remote.get(SyncEngine.INDEX_KEY)!!.bytes
        assertTrue(
            "大索引应以 gzip 存储",
            SyncIndexCompression.isGzip(storedIndex)
        )
        val other = SyncReplica.inMemory("device-b")
        val pulled = SyncEngine(other).pull(remote)
        assertTrue(pulled.toString(), pulled.succeeded)
        assertEquals(120, pulled.pulled)

        // 把远端索引换回旧版未压缩形态，新设备仍可读。
        val plain = SyncIndexCompression.unpack(storedIndex)
        val plainBytes = plain.toByteArray(StandardCharsets.UTF_8)
        assertEquals(
            sha256Hex(plainBytes),
            remote.putConditional(
                SyncEngine.INDEX_KEY, plainBytes, sha256Hex(storedIndex)
            )
        )
        val third = SyncReplica.inMemory("device-c")
        val pulledPlain = SyncEngine(third).pull(remote)
        assertTrue(pulledPlain.toString(), pulledPlain.succeeded)
        assertEquals(120, pulledPlain.pulled)
    }

    @Test
    fun conditionalCacheHeadersAndInvalidation() {
        val cache = ConditionalObjectCache()
        cache.put(
            "index/head.sync", "\"etag-1\"",
            "Wed, 01 Jan 2027 00:00:00 GMT", "body".toByteArray()
        )
        val entry = cache.get("index/head.sync")!!
        // 有 ETag 只发 If-None-Match，不同时发时间条件。
        assertEquals(
            mapOf("If-None-Match" to "\"etag-1\""),
            cache.conditionalHeaders(entry)
        )
        cache.put(
            "meta/space.sync", null,
            "Wed, 01 Jan 2027 00:00:00 GMT", "meta".toByteArray()
        )
        assertEquals(
            mapOf("If-Modified-Since" to "Wed, 01 Jan 2027 00:00:00 GMT"),
            cache.conditionalHeaders(cache.get("meta/space.sync")!!)
        )
        // 非索引类对象不缓存；无校验器不缓存。
        cache.put("blobs/abc", "\"e\"", null, "x".toByteArray())
        assertNull(cache.get("blobs/abc"))
        cache.put("index/head.sync", null, null, "x".toByteArray())
        assertNull(cache.get("index/head.sync"))
        cache.put("index/head.sync", "\"e2\"", null, "y".toByteArray())
        cache.invalidate("index/head.sync")
        assertNull(cache.get("index/head.sync"))
        assertTrue(
            ConditionalObjectCache.isCacheableKey("index/checkpoint-9.sync")
        )
        assertFalse(ConditionalObjectCache.isCacheableKey("changes/a.sync"))
    }

    @Test
    fun s3ConditionalGetSendsIfNoneMatchAndReusesOn304() {
        val adapter = S3SyncAdapter(
            S3Config(
                endpoint = "https://s3.example.com", region = "us-east-1",
                bucket = "audit-bucket", accessKeyId = "ak",
                secretAccessKey = "sk", prefix = "audit/v1",
                pathStyle = true
            ),
            sleeper = {}
        )
        val body = "index-body".toByteArray()
        val seenConditionals = mutableListOf<String?>()
        adapter.transport = { _, method, _, headers, _ ->
            when (method) {
                "GET" -> {
                    seenConditionals += headers["if-none-match"]
                    if (headers["if-none-match"] == "\"etag-9\"") {
                        HttpSyncResult(304, emptyMap(), ByteArray(0))
                    } else {
                        HttpSyncResult(
                            200,
                            mapOf(
                                "etag" to listOf("\"etag-9\""),
                                "last-modified" to
                                    listOf("Wed, 01 Jan 2027 00:00:00 GMT")
                            ),
                            body
                        )
                    }
                }
                "PUT" -> HttpSyncResult(200, emptyMap(), ByteArray(0))
                else -> HttpSyncResult(404, emptyMap(), ByteArray(0))
            }
        }
        assertArrayEquals(body, adapter.get("index/head.sync")!!.bytes)
        assertArrayEquals(body, adapter.get("index/head.sync")!!.bytes)
        assertEquals(listOf(null, "\"etag-9\""), seenConditionals)
        // 本机写后失效：下一次 GET 不带旧条件头。
        assertTrue(adapter.putIfAbsent("index/head.sync", body))
        assertArrayEquals(body, adapter.get("index/head.sync")!!.bytes)
        assertEquals(null, seenConditionals.last())
    }

    @Test
    fun probeCacheDecodeRejectsExpiredCorruptAndMissingStrategy() {
        val now = 1_800_000_000_000L
        fun value(
            probedAt: Long = now,
            conditional: String = "true",
            maxBytes: String = "67108864",
            strategy: String = "IF_NONE_MATCH",
            deadProps: String = "true"
        ) = listOf(
            conditional, "true", "true", "true",
            maxBytes, probedAt.toString(), strategy, deadProps
        ).joinToString("|")

        val ok = SyncChannels.decodeProbeCache(
            value(), SyncChannel.WEBDAV, now
        )
        assertTrue(ok!!.caps.supportsMultiDeviceWrite())
        assertEquals("IF_NONE_MATCH", ok.strategy)
        // 过期、未来时间戳、坏布尔、超大上限、坏死属性值都不采信。
        assertNull(
            SyncChannels.decodeProbeCache(
                value(probedAt = now - SyncChannels.PROBE_CACHE_TTL_MS - 1),
                SyncChannel.WEBDAV, now
            )
        )
        assertNull(
            SyncChannels.decodeProbeCache(
                value(probedAt = now + 2L * 24 * 60 * 60 * 1000),
                SyncChannel.WEBDAV, now
            )
        )
        assertNull(
            SyncChannels.decodeProbeCache(
                value(conditional = "yes"), SyncChannel.WEBDAV, now
            )
        )
        assertNull(
            SyncChannels.decodeProbeCache(
                value(maxBytes = "999999999999"), SyncChannel.WEBDAV, now
            )
        )
        assertNull(
            SyncChannels.decodeProbeCache(
                value(deadProps = "maybe"), SyncChannel.WEBDAV, now
            )
        )
        // WebDAV 缺实测策略（旧 6 段）必须重探；S3 6 段可读。
        val six = listOf(
            "true", "true", "true", "true", "67108864", now.toString()
        ).joinToString("|")
        assertNull(
            SyncChannels.decodeProbeCache(six, SyncChannel.WEBDAV, now)
        )
        assertTrue(
            SyncChannels.decodeProbeCache(six, SyncChannel.S3, now) != null
        )
        // OneDrive 指纹随空间变化：换空间探针缓存必然失效。
        val params = SyncChannelParams(oneDrivePrefix = "daytrace/v1")
        assertNotEquals(
            params.fingerprint(SyncChannel.ONEDRIVE, "space-1", null),
            params.fingerprint(SyncChannel.ONEDRIVE, "space-2", null)
        )
        assertNotEquals(
            params.fingerprint(SyncChannel.ONEDRIVE, null, null),
            params.fingerprint(SyncChannel.ONEDRIVE, "space-1", null)
        )
    }
}
