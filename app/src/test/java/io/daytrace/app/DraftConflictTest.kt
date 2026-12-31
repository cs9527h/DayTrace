package io.daytrace.app

import io.daytrace.app.sync.DraftBase
import io.daytrace.app.sync.DraftBaseState
import io.daytrace.app.sync.DraftSaveDecision
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.EntityKind
import io.daytrace.app.sync.SyncChange
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.VersionVector
import io.daytrace.app.sync.VersionedRecord
import io.daytrace.app.sync.decideDraftSave
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 第六阶段子任务 A：草稿冲突保护。全部合成数据。
 * 覆盖保存判定矩阵、冲突并入与解决、重启后冲突不丢。
 */
class DraftConflictTest {

    private val tempDirs = mutableListOf<File>()

    @After
    fun cleanTempDirs() {
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun entry(text: String) = EntryPayload(
        text = text,
        epochMilli = 1_700_000_000_000L,
        zoneId = "Asia/Shanghai"
    )

    private fun record(
        text: String?,
        vector: VersionVector,
        deviceId: String = "device-a"
    ) = VersionedRecord(
        entityId = "entry-1",
        kind = EntityKind.ENTRY,
        vector = vector,
        payload = text?.let { entry(it) },
        lastChangeId = "change-$deviceId-${vector.entries.values.sum()}",
        lastDeviceId = deviceId,
        wallTimeEpochMilli = 1_700_000_000_000L
    )

    @Test
    fun decisionMatrix() {
        val baseRecord = record("原文", VersionVector.of("device-a" to 1L))
        val base = DraftBaseState.Captured(DraftBase.of(baseRecord))

        // 当前未变：正常保存。
        assertEquals(
            DraftSaveDecision.SAVE,
            decideDraftSave(base, baseRecord, entry("改后"))
        )
        // 草稿未改且当前未变：已是当前内容。
        assertEquals(
            DraftSaveDecision.ALREADY_CURRENT,
            decideDraftSave(base, baseRecord, entry("原文"))
        )
        // 远端已更新、草稿与两者都不同：冲突保留双方。
        val remote = record(
            "远端新版", VersionVector.of("device-a" to 1L, "device-b" to 1L),
            deviceId = "device-b"
        )
        assertEquals(
            DraftSaveDecision.CONFLICT,
            decideDraftSave(base, remote, entry("本机草稿"))
        )
        // 草稿与远端恰好一致：已是当前内容。
        assertEquals(
            DraftSaveDecision.ALREADY_CURRENT,
            decideDraftSave(base, remote, entry("远端新版"))
        )
        // 草稿未改而远端已更新：保留远端，不保存。
        assertEquals(
            DraftSaveDecision.UNCHANGED_FROM_BASE,
            decideDraftSave(base, remote, entry("原文"))
        )
        // 打开后被永久删除（墓碑）：草稿与删除相遇进冲突。
        val tombstone = record(
            null, VersionVector.of("device-a" to 1L, "device-b" to 1L),
            deviceId = "device-b"
        )
        assertEquals(
            DraftSaveDecision.CONFLICT,
            decideDraftSave(base, tombstone, entry("本机草稿"))
        )
        // 当前记录消失：同样冲突，不静默复活也不丢弃。
        assertEquals(
            DraftSaveDecision.CONFLICT,
            decideDraftSave(base, null, entry("本机草稿"))
        )
        // 新建：当前不存在正常保存；已被别人创建则冲突。
        val newBase = DraftBaseState.Captured(null)
        assertEquals(
            DraftSaveDecision.SAVE,
            decideDraftSave(newBase, null, entry("新日记"))
        )
        assertEquals(
            DraftSaveDecision.CONFLICT,
            decideDraftSave(newBase, remote, entry("新日记"))
        )
        // 遗留草稿无基版本：与当前不同即冲突，相同则已是当前。
        assertEquals(
            DraftSaveDecision.CONFLICT,
            decideDraftSave(DraftBaseState.Unknown, remote, entry("旧草稿"))
        )
        assertEquals(
            DraftSaveDecision.ALREADY_CURRENT,
            decideDraftSave(DraftBaseState.Unknown, remote, entry("远端新版"))
        )
        // 旧路径未提供基版本：保持旧行为。
        assertEquals(
            DraftSaveDecision.SAVE,
            decideDraftSave(DraftBaseState.Unspecified, remote, entry("直存"))
        )
        // 实体已在冲突中：草稿并入冲突，不静默解决。
        assertEquals(
            DraftSaveDecision.CONFLICT,
            decideDraftSave(base, remote, entry("第三份"), listOf(baseRecord, remote))
        )
        assertEquals(
            DraftSaveDecision.ALREADY_CURRENT,
            decideDraftSave(base, remote, entry("远端新版"), listOf(baseRecord, remote))
        )
    }

    @Test
    fun draftConflictPreservesBothAndResolves() {
        val a = SyncReplica.inMemory("device-a")
        val b = SyncReplica.inMemory("device-b")
        a.upsertEntry("entry-1", entry("共同原文"))
        val created = a.pendingChanges().single()
        b.applyRemote(created)

        // A 打开编辑器记录基版本；期间 B 修改并同步回 A。
        val base = DraftBaseState.Captured(DraftBase.of(a.record("entry-1")!!))
        b.upsertEntry("entry-1", entry("B 的新版"))
        a.applyRemote(b.pendingChanges().single())
        assertEquals("B 的新版", (a.record("entry-1")!!.payload as EntryPayload).text)

        // A 保存草稿：不覆盖 B，草稿并入冲突，双方保留。
        val conflict = a.recordDraftConflict(
            "entry-1", EntityKind.ENTRY, base, entry("A 的草稿")
        )
        assertNotNull(conflict)
        val texts = conflict!!.versions
            .map { (it.payload as EntryPayload).text }.toSet()
        assertEquals(setOf("B 的新版", "A 的草稿"), texts)
        assertEquals(
            "B 的新版",
            (a.record("entry-1")!!.payload as EntryPayload).text
        )

        // 用户选保留草稿版本：新变更覆盖全部分支，B 收敛。
        val draftVersion = conflict.versions.single {
            (it.payload as EntryPayload).text == "A 的草稿"
        }
        a.resolveConflictWith("entry-1", draftVersion)
        assertNull(a.conflict("entry-1"))
        val resolution = a.pendingChanges().last()
        b.applyRemote(resolution)
        assertEquals(
            "A 的草稿",
            (b.record("entry-1")!!.payload as EntryPayload).text
        )
    }

    @Test
    fun draftConflictSurvivesReopen() {
        val dir = Files.createTempDirectory("draft-conflict").toFile()
            .also { tempDirs += it }
        val replica = SyncReplica.open(dir, "device-a")
        replica.upsertEntry("entry-1", entry("原文"))
        val base = DraftBaseState.Captured(DraftBase.of(replica.record("entry-1")!!))
        // 模拟远端更新到达。
        replica.applyRemote(
            SyncChange(
                changeId = "remote-1",
                entityId = "entry-1",
                kind = EntityKind.ENTRY,
                deviceId = "device-b",
                vector = VersionVector.of("device-a" to 1L, "device-b" to 1L),
                payload = entry("远端新版"),
                wallTimeEpochMilli = 1_700_000_001_000L
            )
        )
        assertNotNull(
            replica.recordDraftConflict(
                "entry-1", EntityKind.ENTRY, base, entry("重启前的草稿")
            )
        )

        // 进程重启：冲突双方仍在，主版本未被草稿覆盖。
        val reopened = SyncReplica.open(dir, "device-a")
        val conflict = reopened.conflict("entry-1")
        assertNotNull(conflict)
        val texts = conflict!!.versions
            .map { (it.payload as EntryPayload).text }.toSet()
        assertEquals(setOf("远端新版", "重启前的草稿"), texts)
        assertEquals(
            "远端新版",
            (reopened.record("entry-1")!!.payload as EntryPayload).text
        )
        assertTrue(reopened.hasConflicts())
    }

    @Test
    fun noConflictWhenRemoteUnchanged() {
        val a = SyncReplica.inMemory("device-a")
        a.upsertEntry("entry-1", entry("原文"))
        val base = DraftBaseState.Captured(DraftBase.of(a.record("entry-1")!!))
        assertNull(
            a.recordDraftConflict(
                "entry-1", EntityKind.ENTRY, base, entry("正常改后")
            )
        )
        assertNull(a.conflict("entry-1"))
    }
}
