package io.daytrace.app

import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.SpaceMeta
import io.daytrace.app.sync.SyncChannelMigration
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncIndexCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 渠道迁移对象复制：幂等续传、拒绝覆盖、空间核对、源数据保留。 */
class SyncMigrationTest {

    private fun seeded(spaceId: String = "space-test"): MemoryAdapter {
        val adapter = MemoryAdapter()
        adapter.putIfAbsent(
            SyncEngine.META_KEY,
            SyncIndexCodec.encodeMeta(
                SpaceMeta(spaceId, 1, "aes256gcm-v1:fp", 1L)
            ).toByteArray(Charsets.UTF_8)
        )
        adapter.putIfAbsent("changes/a.sync", byteArrayOf(1, 2, 3))
        adapter.putIfAbsent("blobs/b", ByteArray(1024) { it.toByte() })
        adapter.putIfAbsent("registry/dev1.sync", byteArrayOf(9))
        return adapter
    }

    @Test
    fun migrateCopiesAllObjectsAndKeepsSource() {
        val source = seeded()
        val target = MemoryAdapter()
        val report = SyncChannelMigration.migrate(source, target, "space-test")
        assertEquals(4, report.totalObjects)
        assertEquals(4, report.copiedObjects)
        assertEquals(0, report.skippedIdentical)
        assertTrue(report.copiedBytes > 0)
        // 源数据保留、目标逐字一致。
        assertEquals(4, source.list("").size)
        for (meta in source.list("")) {
            assertTrue(
                source.get(meta.key)!!.bytes
                    .contentEquals(target.get(meta.key)!!.bytes)
            )
        }
        // 重跑幂等：全部同内容跳过。
        val again = SyncChannelMigration.migrate(source, target, "space-test")
        assertEquals(0, again.copiedObjects)
        assertEquals(4, again.skippedIdentical)
    }

    @Test
    fun migrateRefusesToOverwriteDifferentContent() {
        val source = seeded()
        val target = MemoryAdapter()
        target.putIfAbsent("changes/a.sync", byteArrayOf(7, 7, 7))
        try {
            SyncChannelMigration.migrate(source, target, "space-test")
            fail("同名不同内容必须拒绝覆盖")
        } catch (_: SyncException.Integrity) {
            // 预期
        }
        assertTrue(
            target.get("changes/a.sync")!!.bytes
                .contentEquals(byteArrayOf(7, 7, 7))
        )
    }

    @Test
    fun migrateRefusesForeignSpaceOnEitherSide() {
        val source = seeded("space-a")
        val target = seeded("space-b")
        try {
            SyncChannelMigration.migrate(source, target, "space-a")
            fail("目标已有其他空间必须拒绝")
        } catch (_: SyncException.Integrity) {
            // 预期
        }
        try {
            SyncChannelMigration.migrate(source, MemoryAdapter(), "space-b")
            fail("源空间与期望不一致必须拒绝")
        } catch (_: SyncException.Integrity) {
            // 预期
        }
    }

    @Test
    fun writingWithoutCrossDeviceFreezeFailsBeforeFirstObject() {
        val source = seeded()
        val target = MemoryAdapter()
        val live = object : io.daytrace.app.sync.SyncAdapter by source {}
        org.junit.Assert.assertThrows(SyncException.Capability::class.java) {
            SyncChannelMigration.migrate(live, target, "space-test")
        }
        assertTrue(target.list("").isEmpty())
        assertTrue(source.list("").isNotEmpty())
    }

    @Test
    fun migrateEmptySourceIsNoOp() {
        val report = SyncChannelMigration.migrate(
            MemoryAdapter(), MemoryAdapter(), "space-test"
        )
        assertEquals(0, report.totalObjects)
        assertEquals(0, report.copiedObjects)
    }
}
