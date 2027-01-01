package io.daytrace.app

import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.FaultAdapter
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.SyncAdapter
import io.daytrace.app.sync.SyncCrypto
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncKeyLifecycle
import io.daytrace.app.sync.SyncReplica
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.security.KeyPair

/**
 * 第六阶段子任务 A：设备登记/撤销与数据密钥轮换。全部合成数据。
 * 覆盖撤销真失效（取不到新密钥、同步被拒、同名重登记拒绝）、
 * 轮换中断可恢复、旧密文回退可读、凭据与数据密钥独立。
 */
class SyncKeyLifecycleTest {

    private val spaceId = "space-test"

    private fun entry(text: String) = EntryPayload(
        text = text,
        epochMilli = 1_700_000_000_000L,
        zoneId = "Asia/Shanghai"
    )

    private class Device(
        val deviceId: String,
        val keyPair: KeyPair = SyncKeyLifecycle.generateDeviceKeyPair()
    ) {
        val replica: SyncReplica = SyncReplica.inMemory(deviceId)
        fun engine(dataKey: ByteArray, previous: ByteArray? = null, epoch: Long = 1L) =
            SyncEngine(
                replica, dataKey = dataKey, expectedSpaceId = "space-test",
                previousDataKey = previous, keyEpoch = epoch
            )
        fun entryText(entityId: String): String? =
            (replica.record(entityId)?.payload as? EntryPayload)?.text
    }

    @Test
    fun registerAndFetchDataKey() {
        val remote = MemoryAdapter()
        val dataKey = SyncCrypto.generateDataKey()
        val a = Device("device-a")
        SyncKeyLifecycle.registerDevice(
            remote, spaceId, a.deviceId, a.keyPair.public, dataKey, epoch = 1L
        )
        val (epoch, fetched) = SyncKeyLifecycle.fetchDataKey(
            remote, spaceId, a.deviceId, a.keyPair.private
        )
        assertEquals(1L, epoch)
        assertArrayEquals(dataKey, fetched)

        // 别人的私钥解不开本机包装。
        val stranger = Device("device-x")
        assertThrows(SyncException.Permanent::class.java) {
            SyncKeyLifecycle.fetchDataKey(
                remote, spaceId, a.deviceId, stranger.keyPair.private
            )
        }
        // 未登记设备取不到密钥。
        assertThrows(SyncException.Permanent::class.java) {
            SyncKeyLifecycle.fetchDataKey(
                remote, spaceId, stranger.deviceId, stranger.keyPair.private
            )
        }
    }

    @Test
    fun revokedDeviceCannotFetchNewKeyOrSync() {
        val remote = MemoryAdapter()
        val oldKey = SyncCrypto.generateDataKey()
        val a = Device("device-a")
        val b = Device("device-b")
        val regA = SyncKeyLifecycle.registerDevice(
            remote, spaceId, a.deviceId, a.keyPair.public, oldKey, 1L
        )
        val regB = SyncKeyLifecycle.registerDevice(
            remote, spaceId, b.deviceId, b.keyPair.public, oldKey, 1L
        )
        a.replica.upsertEntry("entry-1", entry("轮换前的内容"))
        assertTrue(a.engine(oldKey).sync(remote).succeeded)
        assertTrue(b.engine(oldKey).sync(remote).succeeded)
        assertEquals("轮换前的内容", b.entryText("entry-1"))

        // 撤销 B 并轮换到新世代（只为 A 包装）。
        SyncKeyLifecycle.revokeDevice(
            remote, spaceId, b.deviceId, regB.publicKeyBase64, oldKey, epoch = 1L
        )
        val newKey = SyncCrypto.generateDataKey()
        SyncKeyLifecycle.publishRotation(
            remote, spaceId, listOf(regA), listOf(b.deviceId),
            newKey, newEpoch = 2L, currentKey = oldKey
        )

        // B 取不到新密钥（包装对象已删）。
        assertNull(SyncKeyLifecycle.readWrappedKey(remote, spaceId, b.deviceId))
        assertThrows(SyncException.Permanent::class.java) {
            SyncKeyLifecycle.fetchDataKey(
                remote, spaceId, b.deviceId, b.keyPair.private
            )
        }
        // B 以旧密钥同步被拒（注册表已以新密钥重写/撤销记录生效，
        // 且空间指纹将在 A 推送后推进；此处注册表检查先行拒绝）。
        b.replica.upsertEntry("entry-2", entry("撤销后不应写出"))
        val report = b.engine(oldKey).push(remote)
        assertTrue(report.failures > 0)
        // B 不能以同一设备身份重新登记绕过撤销。
        assertThrows(SyncException.Permanent::class.java) {
            SyncKeyLifecycle.registerDevice(
                remote, spaceId, b.deviceId, b.keyPair.public, newKey, 2L
            )
        }

        // A 凭私钥取新密钥，带上一世代回退同步：旧内容可读、
        // 新内容以新密钥写出。
        val (epoch, fetched) = SyncKeyLifecycle.fetchDataKey(
            remote, spaceId, a.deviceId, a.keyPair.private
        )
        assertEquals(2L, epoch)
        assertArrayEquals(newKey, fetched)
        a.replica.upsertEntry("entry-3", entry("轮换后的内容"))
        val aReport = a.engine(fetched, previous = oldKey, epoch = 2L).sync(remote)
        assertTrue(aReport.succeeded)
        assertEquals("轮换前的内容", a.entryText("entry-1"))
        assertEquals("轮换后的内容", a.entryText("entry-3"))
        // B 的撤销后条目没有进入远端。
        assertNull(a.entryText("entry-2"))

        // 新设备 C 凭新密钥 + 上一世代回退能读全部历史。
        val c = Device("device-c")
        val cReport = c.engine(newKey, previous = oldKey, epoch = 2L).sync(remote)
        assertTrue(cReport.succeeded)
        assertEquals("轮换前的内容", c.entryText("entry-1"))
        assertEquals("轮换后的内容", c.entryText("entry-3"))
    }

    @Test
    fun rotationInterruptResumesIdempotently() {
        val remote = MemoryAdapter()
        val oldKey = SyncCrypto.generateDataKey()
        val a = Device("device-a")
        val b = Device("device-b")
        val regA = SyncKeyLifecycle.registerDevice(
            remote, spaceId, a.deviceId, a.keyPair.public, oldKey, 1L
        )
        val regB = SyncKeyLifecycle.registerDevice(
            remote, spaceId, b.deviceId, b.keyPair.public, oldKey, 1L
        )
        val newKey = SyncCrypto.generateDataKey()

        // 发布中途故障：清单未推进，设备不得切换世代。
        val faulty = FaultAdapter(remote)
        faulty.failNext(1)
        assertThrows(SyncException::class.java) {
            SyncKeyLifecycle.publishRotation(
                faulty, spaceId, listOf(regA, regB), emptyList(),
                newKey, newEpoch = 2L, currentKey = oldKey
            )
        }
        assertNull(SyncKeyLifecycle.readManifest(remote, spaceId))

        // 重跑同一轮换收敛；再重跑幂等。
        val manifest = SyncKeyLifecycle.publishRotation(
            remote, spaceId, listOf(regA, regB), emptyList(),
            newKey, newEpoch = 2L, currentKey = oldKey
        )
        assertEquals(2L, manifest.epoch)
        val again = SyncKeyLifecycle.publishRotation(
            remote, spaceId, listOf(regA, regB), emptyList(),
            newKey, newEpoch = 2L, currentKey = oldKey
        )
        assertEquals(2L, again.epoch)
        for (device in listOf(a, b)) {
            val (epoch, fetched) = SyncKeyLifecycle.fetchDataKey(
                remote, spaceId, device.deviceId, device.keyPair.private
            )
            assertEquals(2L, epoch)
            assertArrayEquals(newKey, fetched)
        }
        // 设备密钥对不随数据密钥轮换变化（凭据独立）。
        val (epochB, _) = SyncKeyLifecycle.fetchDataKey(
            remote, spaceId, b.deviceId, b.keyPair.private
        )
        assertEquals(2L, epochB)
    }

    @Test
    fun uncommittedRotationNotFetchable() {
        val remote = MemoryAdapter()
        val oldKey = SyncCrypto.generateDataKey()
        val a = Device("device-a")
        val regA = SyncKeyLifecycle.registerDevice(
            remote, spaceId, a.deviceId, a.keyPair.public, oldKey, 1L
        )
        // 只写包装对象、不推进清单（模拟发布中断在提交点前）。
        val newKey = SyncCrypto.generateDataKey()
        SyncKeyLifecycle.writeWrappedKey(
            remote,
            SyncKeyLifecycle.wrapDataKeyForDevice(
                spaceId, a.deviceId, 2L, a.keyPair.public, newKey
            )
        )
        assertThrows(SyncException.Transient::class.java) {
            SyncKeyLifecycle.fetchDataKey(remote, spaceId, a.deviceId, a.keyPair.private)
        }
        // 清单在世代 1 时同样必须拒绝切换。
        SyncKeyLifecycle.publishRotation(
            remote, spaceId, listOf(regA), emptyList(), oldKey, newEpoch = 1L, currentKey = oldKey
        )
        SyncKeyLifecycle.writeWrappedKey(
            remote,
            SyncKeyLifecycle.wrapDataKeyForDevice(
                spaceId, a.deviceId, 2L, a.keyPair.public, newKey
            )
        )
        assertThrows(SyncException.Transient::class.java) {
            SyncKeyLifecycle.fetchDataKey(
                remote, spaceId, a.deviceId, a.keyPair.private
            )
        }
    }

    @Test
    fun reencryptObjectAndStream() {
        val oldKey = SyncCrypto.generateDataKey()
        val newKey = SyncCrypto.generateDataKey()
        val plain = "合成正文".toByteArray()
        val container = SyncCrypto.encrypt(oldKey, plain, "changes/x.sync")
        val rotated = SyncKeyLifecycle.reencryptObjectBytes(
            oldKey, newKey, "changes/x.sync", container
        )
        assertArrayEquals(plain, SyncCrypto.decrypt(newKey, rotated, "changes/x.sync"))
        assertThrows(SyncCrypto.SyncCryptoException::class.java) {
            SyncCrypto.decrypt(oldKey, rotated, "changes/x.sync")
        }

        // 分片流式重加密。
        val big = ByteArray(300_000) { (it % 251).toByte() }
        val chunked = io.daytrace.app.sync.SyncChunkedCrypto.encrypt(
            oldKey, big, "blobs/big", chunkBytes = 64 * 1024
        )
        val out = ByteArrayOutputStream()
        SyncKeyLifecycle.reencryptStream(
            oldKey, newKey, "blobs/big", chunked.inputStream(), out
        )
        assertArrayEquals(
            big,
            io.daytrace.app.sync.SyncChunkedCrypto.decrypt(
                newKey, out.toByteArray(), "blobs/big"
            )
        )
        assertTrue(SyncKeyLifecycle.isChunkedContainer(out.toByteArray()))
        assertFalse(SyncKeyLifecycle.isChunkedContainer(container))
    }

    @Test
    fun engineReencryptRemoteAfterRotation() {
        val remote = MemoryAdapter()
        val oldKey = SyncCrypto.generateDataKey()
        val a = Device("device-a")
        val photo = ByteArray(2 * 1024 * 1024 + 13) { (it % 241).toByte() }
        val hash = a.replica.putBlob(photo)
        a.replica.upsertEntry("entry-1", entry("带大附件").copy(photoHashes = listOf(hash)))
        assertTrue(a.engine(oldKey).sync(remote).succeeded)
        val oldBlobKeys = remote.list("blobs/").map { it.key }
        assertEquals(1, oldBlobKeys.size)

        // 轮换后重加密远端：旧附件键消失、新键可读、历史完整。
        val newKey = SyncCrypto.generateDataKey()
        val count = a.engine(newKey, previous = oldKey, epoch = 2L)
            .reencryptRemote(remote)
        assertTrue(count >= 2)
        val newBlobKeys = remote.list("blobs/").map { it.key }
        assertEquals(1, newBlobKeys.size)
        assertFalse(newBlobKeys.single() in oldBlobKeys)

        // 只持新密钥的新设备能拉全部（含大附件）。
        val c = Device("device-c")
        val report = c.engine(newKey, epoch = 2L).sync(remote)
        assertTrue(report.succeeded)
        assertEquals("带大附件", c.entryText("entry-1"))
        assertArrayEquals(photo, c.replica.getBlob(hash))

        // 重加密重跑幂等。
        val again = a.engine(newKey, previous = oldKey, epoch = 2L)
            .reencryptRemote(remote)
        assertTrue(again >= 2)
        val d = Device("device-d")
        assertTrue(d.engine(newKey, epoch = 2L).sync(remote).succeeded)
        assertArrayEquals(photo, d.replica.getBlob(hash))
    }
}
