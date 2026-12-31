package io.daytrace.app

import io.daytrace.app.sync.AppearancePayload
import io.daytrace.app.sync.EntityKind
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.JoinClassification
import io.daytrace.app.sync.ReplicaBackend
import io.daytrace.app.sync.ReplicaState
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.appearancePayload
import io.daytrace.app.sync.classifyJoin
import io.daytrace.app.sync.entryPayload
import io.daytrace.app.sync.payloadEntry
import io.daytrace.app.sync.recordLocalChange
import io.daytrace.app.sync.requireJoinAllowed
import io.daytrace.app.sync.sha256Hex
import io.daytrace.app.sync.stampPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.LocalDate
import java.util.UUID

/** 业务 <-> 同步桥接的纯 JVM 测试（合成数据）。 */
class BusinessSyncTest {

    private fun hash(seed: String) = sha256Hex(seed)

    @Test fun entryPayloadRoundTripPreservesEverything() {
        val photoA = UUID.randomUUID().toString()
        val photoB = UUID.randomUUID().toString()
        val entry = Entry(
            time = 1767225600000L, text = "正文\n第二行", photos = listOf(photoB, photoA),
            tags = "学习 旅行", mood = "平静", weather = "晴", favorite = true,
            deleted = true, zone = "Asia/Shanghai"
        )
        val payload = entryPayload(entry, listOf(hash("b"), hash("a")))
        // 照片顺序即展示顺序，哈希列表不得重排。
        assertEquals(listOf(hash("b"), hash("a")), payload.photoHashes)
        assertEquals(listOf("学习", "旅行"), payload.tags)
        assertTrue(payload.trashed && payload.favorite)
        val restored = payloadEntry(entry.id, payload, listOf(photoB, photoA))
        assertEquals(entry, restored)
    }

    @Test fun tagSeparatorsNormalizeWithoutLoss() {
        val entry = Entry(text = "x", tags = "#学习，旅行 学习")
        val payload = entryPayload(entry, emptyList())
        assertEquals(listOf("学习", "旅行"), payload.tags)
        assertEquals("学习 旅行", payloadEntry(entry.id, payload, emptyList()).tags)
    }

    @Test fun stampAndAppearancePayloadsUseStableIds() {
        val stamp = stampPayload(LocalDate.of(2026, 12, 31), "travel")
        assertEquals(StampPayload("2026-12-31", "travel"), stamp)
        val appearance = appearancePayload(
            mapOf("dark" to "2", "language" to "en", "unknown" to "x")
        )
        assertEquals(AppearancePayload(mapOf("dark" to "2", "language" to "en")), appearance)
        assertEquals(
            Appearance(2, 1f, false, true, "en"),
            Appearance.fromValues(appearance.values)
        )
    }

    @Test fun legacyStampIndicesMigrateLosslessly() {
        assertEquals("study", legacyStampId(0))
        assertEquals("hope", legacyStampId(47))
        assertEquals("travel", legacyStampId(48))
        assertEquals("travel", legacyStampId(58))
        assertEquals("mountain", legacyStampId(59))
        assertNull(legacyStampId(60))
        assertNull(legacyStampId(-1))
        assertEquals(48, stampIds.size)
        assertEquals(stampIds.size, stampIds.distinct().size)
    }

    @Test fun unchangedLocalWritesDoNotEnqueue() {
        val replica = SyncReplica.inMemory("device-a")
        val entry = Entry(text = "初雪", tags = "冬天")
        val payload = entryPayload(entry, emptyList())
        assertTrue(recordLocalChange(replica, entry.id, EntityKind.ENTRY, payload) != null)
        // 相同载荷重复保存（收藏同值、回收站同状态等）不产生队列膨胀。
        assertNull(recordLocalChange(replica, entry.id, EntityKind.ENTRY, payload))
        assertEquals(1, replica.pendingChanges().size)
        // 收藏切换是真实变更；切回亦然。
        val fav = payload.copy(favorite = true)
        assertTrue(recordLocalChange(replica, entry.id, EntityKind.ENTRY, fav) != null)
        assertNull(recordLocalChange(replica, entry.id, EntityKind.ENTRY, fav))
        // 永久删除产生墓碑；重复删除不入队。
        assertTrue(recordLocalChange(replica, entry.id, EntityKind.ENTRY, null) != null)
        assertNull(recordLocalChange(replica, entry.id, EntityKind.ENTRY, null))
        assertEquals(3, replica.pendingChanges().size)
        assertTrue(replica.record(entry.id)!!.isTombstone)
    }

    @Test fun photoReorderAndTagRenameAreRealChanges() {
        val replica = SyncReplica.inMemory("device-a")
        val id = UUID.randomUUID().toString()
        val base = EntryPayload("x", 1L, "Asia/Shanghai",
            photoHashes = listOf(hash("1"), hash("2")), tags = listOf("旧"))
        recordLocalChange(replica, id, EntityKind.ENTRY, base)
        val reordered = base.copy(photoHashes = listOf(hash("2"), hash("1")))
        assertTrue(recordLocalChange(replica, id, EntityKind.ENTRY, reordered) != null)
        val renamed = reordered.copy(tags = listOf("新"))
        assertTrue(recordLocalChange(replica, id, EntityKind.ENTRY, renamed) != null)
        assertEquals(3, replica.pendingChanges().size)
    }

    @Test fun joinClassificationDistinguishesFourCases() {
        assertEquals(JoinClassification.BLANK, classifyJoin(false, null, "space-1"))
        assertEquals(JoinClassification.EXISTING_DATA, classifyJoin(true, null, "space-1"))
        assertEquals(
            JoinClassification.RETURNING_DEVICE, classifyJoin(true, "space-1", "space-1")
        )
        assertEquals(
            JoinClassification.RETURNING_DEVICE, classifyJoin(false, "space-1", "space-1")
        )
        assertEquals(JoinClassification.WRONG_SPACE, classifyJoin(true, "space-2", "space-1"))
        assertEquals(JoinClassification.WRONG_SPACE, classifyJoin(false, "space-2", "space-1"))
    }

    @Test fun joinGateRejectsWrongSpaceAndUnconfirmedMerge() {
        requireJoinAllowed(JoinClassification.BLANK, false)
        requireJoinAllowed(JoinClassification.RETURNING_DEVICE, false)
        requireJoinAllowed(JoinClassification.EXISTING_DATA, true)
        try {
            requireJoinAllowed(JoinClassification.EXISTING_DATA, false)
            fail("已有数据未确认合并应被拒绝")
        } catch (_: SyncException.Permanent) {
        }
        try {
            requireJoinAllowed(JoinClassification.WRONG_SPACE, true)
            fail("无关空间即使确认也应被拒绝")
        } catch (_: SyncException.Permanent) {
        }
    }

    /** 故障注入后端：persist 可被设置为抛错，模拟事务中断/强杀。 */
    private class FlakyBackend : ReplicaBackend {
        var stored: ReplicaState? = null
        var failPersist = false
        private val blobs = mutableMapOf<String, ByteArray>()
        override fun persist(state: ReplicaState) {
            if (failPersist) throw SyncException.Transient("模拟事务中断")
            stored = state
        }
        override fun putBlob(bytes: ByteArray): String =
            sha256Hex(bytes).also { blobs[it] = bytes.copyOf() }
        override fun hasBlob(hash: String) = hash in blobs
        override fun getBlob(hash: String) = blobs[hash]?.copyOf()
        override fun blobHashes() = blobs.keys.toSet()
    }

    @Test fun failedPersistNeverAdvancesStoredState() {
        // Store 业务路径的 copy-on-write 模式：由已存状态重建状态机、
        // 变更、同事务提交；提交失败丢弃状态机，已存状态保持原样，
        // 业务写入与变更日志不会只落一半。
        val backend = FlakyBackend()
        val entry = Entry(text = "第一篇")
        val replica = SyncReplica.fromState(ReplicaState("device-a"))
        recordLocalChange(replica, entry.id, EntityKind.ENTRY, entryPayload(entry, emptyList()))
        backend.persist(replica.exportState())
        val committed = backend.stored!!

        val next = SyncReplica.fromState(committed)
        recordLocalChange(
            next, entry.id, EntityKind.ENTRY,
            entryPayload(entry.copy(text = "改过"), emptyList())
        )
        backend.failPersist = true
        try {
            backend.persist(next.exportState())
            fail("应抛错")
        } catch (_: SyncException.Transient) {
        }
        assertEquals(committed, backend.stored)
        // 重启后由已存状态重建：仍是提交前的版本与队列。
        val reopened = SyncReplica.fromState(backend.stored!!)
        assertEquals(1, reopened.pendingChanges().size)
        assertEquals(
            "第一篇",
            (reopened.record(entry.id)!!.payload as EntryPayload).text
        )
    }

    @Test fun exportedStateRebuildsIdenticalReplica() {
        val replica = SyncReplica.inMemory("device-a")
        val entry = Entry(text = "x", favorite = true)
        recordLocalChange(replica, entry.id, EntityKind.ENTRY, entryPayload(entry, emptyList()))
        recordLocalChange(
            replica, "2026-12-31", EntityKind.STAMP,
            stampPayload(LocalDate.of(2026, 12, 31), "hope")
        )
        replica.bindSpace("space-1")
        replica.recordPullCursor(3L, 7L)
        val state = replica.exportState()
        val rebuilt = SyncReplica.fromState(state)
        assertEquals(state, rebuilt.exportState())
        assertEquals("space-1", rebuilt.boundSpaceId())
        assertEquals(3L to 7L, rebuilt.pullCursor())
    }
}
