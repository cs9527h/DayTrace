package io.daytrace.app

import android.content.Context
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import io.daytrace.app.sync.EntityKind
import io.daytrace.app.sync.MemoryAdapter
import io.daytrace.app.sync.ProfilePayload
import io.daytrace.app.sync.SyncEngine
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.JoinClassification
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncChange
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.VersionVector
import io.daytrace.app.sync.sha256Hex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.util.UUID

/**
 * 真实业务接入与旧版迁移的 Robolectric 测试（合成数据，CI 运行）。
 * 覆盖：v0.1.3 数据无损迁移、未加入零队列、加入四分类、业务写入与
 * 变更日志同事务（故障注入回滚）、备份导入产生变更、远端变更物化。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreSyncTest {
    @org.junit.Before fun attachProvider() {
        val info = requireNotNull(context.packageManager.resolveContentProvider(
            "${context.packageName}.files", android.content.pm.PackageManager.GET_META_DATA))
        FileProvider().attachInfo(context, info)
    }
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private fun document(name: String) = File(context.cacheDir, "camera/$name").also {
        it.parentFile!!.mkdirs()
    }
    private fun uri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

    private fun syncRowCount(table: String): Int =
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM $table", null).use {
                if (it.moveToFirst()) it.getInt(0) else 0
            }
        }

    private fun pngFile(name: String, shade: Int): File {
        val bitmap = android.graphics.Bitmap.createBitmap(24, 18, android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.rgb(shade, shade, shade))
        return document(name).also { file ->
            file.outputStream().use {
                check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
            }
        }
    }

    @Test fun v013DatabaseMigratesLosslesslyAndIdempotently() = runBlocking(Dispatchers.IO) {
        // 手工构造 v0.1.3 形态：DB v1 三表 + 邮票/外观/锁偏好。
        val entryId = UUID.randomUUID().toString()
        val photoId = UUID.randomUUID().toString()
        val trashedId = UUID.randomUUID().toString()
        val draftId = UUID.randomUUID().toString()
        val sha = sha256Hex("synthetic-photo")
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.execSQL("""CREATE TABLE records (
                slot TEXT PRIMARY KEY NOT NULL, id TEXT NOT NULL, at INTEGER NOT NULL,
                body TEXT NOT NULL, tags TEXT NOT NULL, mood TEXT NOT NULL, weather TEXT NOT NULL,
                favorite INTEGER NOT NULL, deleted INTEGER NOT NULL, zone TEXT NOT NULL,
                CHECK (slot='draft' OR slot=id))""")
            db.execSQL("CREATE INDEX timeline ON records(at DESC, id)")
            db.execSQL("CREATE TABLE media (id TEXT PRIMARY KEY NOT NULL, sha TEXT NOT NULL)")
            db.execSQL("CREATE INDEX digest ON media(sha)")
            db.execSQL("""CREATE TABLE links (
                slot TEXT NOT NULL REFERENCES records(slot) ON DELETE CASCADE,
                photo TEXT NOT NULL REFERENCES media(id),
                pos INTEGER NOT NULL, PRIMARY KEY(slot,pos), UNIQUE(slot,photo))""")
            db.execSQL("CREATE INDEX owners ON links(photo)")
            db.execSQL("INSERT INTO media VALUES(?,?)", arrayOf(photoId, sha))
            db.execSQL("INSERT INTO records VALUES(?,?,?,?,?,?,?,?,?,?)", arrayOf<Any>(
                entryId, entryId, 1767225600000L, "旧日记", "学习 旅行", "平静", "晴",
                1, 0, "Asia/Shanghai"))
            db.execSQL("INSERT INTO links VALUES(?,?,?)", arrayOf<Any>(entryId, photoId, 0))
            db.execSQL("INSERT INTO records VALUES(?,?,?,?,?,?,?,?,?,?)", arrayOf<Any>(
                trashedId, trashedId, 1767225601000L, "回收站旧文", "", "", "", 0, 1, "Asia/Shanghai"))
            db.execSQL("INSERT INTO records VALUES(?,?,?,?,?,?,?,?,?,?)", arrayOf<Any>(
                "draft", draftId, 1767225602000L, "草稿", "", "", "", 0, 0, "Asia/Shanghai"))
            db.version = 1
        }
        context.getSharedPreferences("day-stamps", Context.MODE_PRIVATE).edit().clear()
            .putInt("2026-01-01", 23).putString("2026-01-02", "hope").commit()
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit().clear()
            .putInt("dark", 1).putBoolean("calendar", false).commit()
        context.getSharedPreferences("privacy", Context.MODE_PRIVATE).edit().clear()
            .putBoolean("secure", true).commit()

        val store = Store(context)
        val entries = store.entries.first()
        assertEquals(setOf(entryId, trashedId), entries.map { it.id }.toSet())
        val entry = entries.single { it.id == entryId }
        assertEquals("旧日记", entry.text)
        assertEquals(listOf(photoId), entry.photos)
        assertTrue(entry.favorite)
        assertTrue(entries.single { it.id == trashedId }.deleted)
        assertEquals(draftId, store.draft()?.id)
        assertEquals(mapOf("2026-01-01" to "travel", "2026-01-02" to "hope"),
            store.snapshot().stamps)
        assertEquals(Appearance(1, 1f, false, false, "zh-CN"), store.appearance())
        // 锁偏好不迁、不动。
        assertTrue(context.getSharedPreferences("privacy", Context.MODE_PRIVATE)
            .getBoolean("secure", false))
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            assertEquals(2, db.version)
            // 迁移后 schema 必须与全新 v2 建库一致：全表集合齐全，
            // records 列定义（名/类型/NOT NULL/主键）与 onCreate 期望
            // 逐列一致，不允许迁移悄悄改动既有表结构。
            val tables = db.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table'", null
            ).use { c -> buildSet { while (c.moveToNext()) add(c.getString(0)) } }
            assertTrue(tables.containsAll(setOf(
                "records", "media", "links", "stamps", "appearance_kv",
                "sync_meta", "sync_entities", "sync_conflicts", "sync_outbox",
                "sync_changes", "sync_acks", "sync_collected", "sync_prepared",
                "sync_pending_deletions", "sync_anchor_entries",
                "sync_anchor_collected"
            )))
            val recordColumns = db.rawQuery(
                "PRAGMA table_info(records)", null
            ).use { c ->
                buildList {
                    while (c.moveToNext()) add(
                        listOf(c.getString(1), c.getString(2),
                            c.getInt(3).toString(), c.getInt(5).toString())
                    )
                }
            }
            assertEquals(listOf(
                listOf("slot", "TEXT", "1", "1"),
                listOf("id", "TEXT", "1", "0"),
                listOf("at", "INTEGER", "1", "0"),
                listOf("body", "TEXT", "1", "0"),
                listOf("tags", "TEXT", "1", "0"),
                listOf("mood", "TEXT", "1", "0"),
                listOf("weather", "TEXT", "1", "0"),
                listOf("favorite", "INTEGER", "1", "0"),
                listOf("deleted", "INTEGER", "1", "0"),
                listOf("zone", "TEXT", "1", "0")
            ), recordColumns)
        }
        // 未加入同步：迁移不产生任何同步行（零操作）。
        assertEquals(0, syncRowCount("sync_entities"))
        assertEquals(0, syncRowCount("sync_outbox"))
        assertFalse(store.syncStatus().joined)
        // 重复打开幂等，数据与 ID 不变。
        val reopened = Store(context)
        assertEquals(entries.toSet(), reopened.entries.first().toSet())
        assertEquals(store.snapshot().stamps, reopened.snapshot().stamps)
        assertEquals(draftId, reopened.draft()?.id)
    }

    @Test fun migrationFailureKeepsLegacyPrefsAndRetries() = runBlocking(Dispatchers.IO) {
        context.getSharedPreferences("day-stamps", Context.MODE_PRIVATE).edit().clear()
            .putInt("2026-01-01", 23).commit()
        // 先建 v2 库但清掉迁移标记并注入故障触发器，模拟迁移中断。
        val store = Store(context)
        store.entries.first()
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.execSQL("DELETE FROM sync_meta WHERE key='stamps_migrated'")
            db.execSQL("DELETE FROM stamps")
            db.execSQL("""CREATE TRIGGER fail_stamp BEFORE INSERT ON stamps
                BEGIN SELECT RAISE(ABORT, 'injected'); END""")
        }
        assertTrue(runCatching { Store(context).entries.first() }.isFailure)
        // 旧偏好原样保留，事务表无半迁移数据。
        assertEquals(23, context.getSharedPreferences("day-stamps", Context.MODE_PRIVATE)
            .getInt("2026-01-01", -1))
        assertEquals(0, syncRowCount("stamps"))
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.execSQL("DROP TRIGGER fail_stamp")
        }
        assertEquals(mapOf("2026-01-01" to "travel"), Store(context).snapshot().stamps)
    }

    @Test fun disabledSyncProducesNoQueueAndSameBehavior() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val entry = Entry(text = "未启用同步", tags = "日常")
        store.save(entry)
        store.favorite(entry.id, true)
        store.setStamp(LocalDate.of(2026, 1, 1), "study")
        store.setAppearance(Appearance(2, 1.15f, true, false, "en"))
        store.trash(setOf(entry.id), true)
        store.trash(setOf(entry.id), false)
        assertEquals(0, syncRowCount("sync_entities"))
        assertEquals(0, syncRowCount("sync_outbox"))
        assertEquals(0, syncRowCount("sync_changes"))
        assertEquals(0, syncRowCount("sync_conflicts"))
        assertFalse(store.syncStatus().joined)
        // 业务行为与旧版一致。
        assertEquals(entry.copy(favorite = true), store.entries.first().single())
        assertEquals(mapOf("2026-01-01" to "study"), store.snapshot().stamps)
        assertEquals(Appearance(2, 1.15f, true, false, "en"), store.appearance())
    }

    @Test fun joinClassificationsAndBaseline() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        // 空白库直接加入。
        assertEquals(JoinClassification.BLANK,
            store.joinSync("space-1", appearanceSync = false, confirmMergeExisting = false))
        assertTrue(store.syncStatus().joined)
        assertEquals(0, store.syncStatus().pendingCount)
        // 旧参与设备恢复：不重生成基线。
        store.save(Entry(text = "加入后写"))
        assertEquals(1, store.syncStatus().pendingCount)
        assertEquals(JoinClassification.RETURNING_DEVICE,
            store.joinSync("space-1", appearanceSync = false, confirmMergeExisting = false))
        assertEquals(1, store.syncStatus().pendingCount)
        // 无关空间恒拒绝，即使确认合并。
        try {
            store.joinSync("space-2", appearanceSync = false, confirmMergeExisting = true)
            fail("无关空间应被拒绝")
        } catch (_: SyncException.Permanent) {
        }
        assertEquals("space-1", store.syncStatus().spaceId)
    }

    @Test fun existingDataJoinRequiresConfirmationThenBaselines() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val first = Entry(text = "存量一", tags = "学习", favorite = true)
        val second = Entry(text = "存量二", deleted = true)
        store.save(first)
        store.save(second)
        store.setStamp(LocalDate.of(2026, 1, 1), "exam")
        store.setAppearance(Appearance(2, 1f, false, true, "zh-CN"))
        try {
            store.joinSync("space-1", appearanceSync = true, confirmMergeExisting = false)
            fail("已有数据未确认应被拒绝")
        } catch (_: SyncException.Permanent) {
        }
        // 拒绝后零状态变更。
        assertFalse(store.syncStatus().joined)
        assertEquals(0, syncRowCount("sync_outbox"))
        assertEquals(JoinClassification.EXISTING_DATA,
            store.joinSync("space-1", appearanceSync = true, confirmMergeExisting = true))
        // 基线：2 日记 + 1 邮票 + 1 外观，ID 原样保留。
        val replica = store.openSyncReplica()
        assertEquals(4, replica.pendingChanges().size)
        assertEquals(setOf(first.id, second.id, "2026-01-01", SyncReplica.APPEARANCE_ENTITY_ID),
            replica.pendingChanges().map { it.entityId }.toSet())
        val payload = replica.record(first.id)!!.payload as EntryPayload
        assertEquals("存量一", payload.text)
        assertTrue(payload.favorite)
        assertTrue((replica.record(second.id)!!.payload as EntryPayload).trashed)
    }

    @Test fun businessWritesRecordChangesAtomically() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        store.joinSync("space-1", appearanceSync = true, confirmMergeExisting = false)
        val photoA = store.importPhoto(uri(pngFile("a.png", 10)), false)
        val photoB = store.importPhoto(uri(pngFile("b.png", 200)), false)
        val entry = Entry(text = "初稿", photos = listOf(photoA, photoB), tags = "旧标签 其他")
        store.save(entry)
        // 改文/时间/照片顺序/标签/心情天气一次保存一条变更。
        store.save(entry.copy(
            text = "改稿", time = entry.time + 60000, photos = listOf(photoB, photoA),
            tags = "新标签 其他", mood = "开心", weather = "雨"))
        store.favorite(entry.id, true)
        store.favorite(entry.id, true) // 同值不入队
        // 标签重命名合并：受影响日记一条变更。
        assertEquals(1, store.replaceTag("新标签", "其他", 1))
        store.setStamp(LocalDate.of(2026, 1, 1), "travel")
        store.setStamp(LocalDate.of(2026, 1, 1), "travel") // 同值不入队
        store.setStamp(LocalDate.of(2026, 1, 1), null)
        store.setAppearance(Appearance(2, 1f, false, true, "zh-CN"))
        store.trash(setOf(entry.id), true)
        store.trash(setOf(entry.id), false)
        store.trash(setOf(entry.id), true)
        store.purge(setOf(entry.id))

        val replica = Store(context).openSyncReplica()
        val changes = replica.pendingChanges()
        // 日记:新建/改稿/收藏/标签/回收站/恢复/回收站/墓碑8
        // + 邮票:选/清2 + 外观改1 = 11（空白加入不建空外观基线）
        assertEquals(11, changes.size)
        val entryChanges = changes.filter { it.entityId == entry.id }
        assertEquals(8, entryChanges.size)
        assertTrue(entryChanges.last().isTombstone)
        val edited = entryChanges[1].payload as EntryPayload
        assertEquals("改稿", edited.text)
        assertEquals(2, edited.photoHashes.size)
        assertTrue(edited.photoHashes[0] != edited.photoHashes[1])
        // 照片顺序：改稿哈希序与新建相反。
        val created = entryChanges[0].payload as EntryPayload
        assertEquals(created.photoHashes.reversed(), edited.photoHashes)
        assertEquals(listOf("其他"), (entryChanges[3].payload as EntryPayload).tags)
        val stampChanges = changes.filter { it.kind == EntityKind.STAMP }
        assertEquals(2, stampChanges.size)
        assertEquals(StampPayload("2026-01-01", "travel"), stampChanges[0].payload)
        assertTrue(stampChanges[1].isTombstone)
        // 重开后状态一致（强杀模拟：新 Store 实例只读已提交事务）。
        assertEquals(changes.map { it.changeId },
            Store(context).openSyncReplica().pendingChanges().map { it.changeId })
        assertTrue(store.entries.first().isEmpty())
    }

    @Test fun interruptedTransactionRollsBackBusinessAndLogTogether() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        store.joinSync("space-1", appearanceSync = false, confirmMergeExisting = false)
        val entry = Entry(text = "提交前")
        store.save(entry)
        val pendingBefore = store.syncStatus().pendingCount
        // 注入故障：sync_outbox 写入时中断，业务行必须一并回滚。
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.execSQL("""CREATE TRIGGER fail_outbox BEFORE INSERT ON sync_outbox
                BEGIN SELECT RAISE(ABORT, 'injected'); END""")
        }
        assertTrue(runCatching { store.save(entry.copy(text = "不应落盘")) }.isFailure)
        assertEquals("提交前", Store(context).entries.first().single().text)
        assertEquals(pendingBefore, Store(context).syncStatus().pendingCount)
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.execSQL("DROP TRIGGER fail_outbox")
        }
        store.save(entry.copy(text = "重试成功"))
        assertEquals("重试成功", Store(context).entries.first().single().text)
        assertEquals(pendingBefore + 1, Store(context).syncStatus().pendingCount)
    }

    @Test fun backupImportProducesSyncChanges() = runBlocking(Dispatchers.IO) {
        val source = Store(context)
        val entry = Entry(text = "备份里的日记", tags = "旅行")
        source.save(entry)
        source.setStamp(LocalDate.of(2026, 1, 1), "travel")
        val archive = uri(document("import.zip"))
        source.export(archive)
        // 清空本地后加入同步，再恢复备份：新增内容产生变更。
        source.trash(setOf(entry.id), true)
        source.purge(setOf(entry.id))
        source.setStamp(LocalDate.of(2026, 1, 1), null)
        source.joinSync("space-1", appearanceSync = false, confirmMergeExisting = false)
        val preview = source.preview(archive)
        assertEquals(1, source.restore(archive, preview))
        val replica = source.openSyncReplica()
        assertEquals(setOf(entry.id, "2026-01-01"),
            replica.pendingChanges().map { it.entityId }.toSet())
        assertEquals(entry, source.entries.first().single())
        assertEquals(mapOf("2026-01-01" to "travel"), source.snapshot().stamps)
        // 重复恢复（全重复）不产生新变更。
        val again = source.preview(archive)
        assertEquals(0, source.restore(archive, again))
        assertEquals(2, source.openSyncReplica().pendingChanges().size)
    }

    @Test fun remoteChangeMaterializesIntoBusinessTables() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        store.joinSync("space-1", appearanceSync = true, confirmMergeExisting = false)
        val replica = store.openSyncReplica()
        // 远端设备的新日记（含照片本体先行暂存）+ 邮票 + 外观。
        val photoBytes = pngFile("remote.png", 77).readBytes()
        val hash = replica.putBlob(photoBytes)
        val remoteEntryId = UUID.randomUUID().toString()
        replica.applyRemote(SyncChange(
            changeId = UUID.randomUUID().toString(), entityId = remoteEntryId,
            kind = EntityKind.ENTRY, deviceId = "remote-device",
            vector = VersionVector.of("remote-device" to 1L),
            payload = EntryPayload("远端日记", 1767225600000L, "Asia/Shanghai",
                photoHashes = listOf(hash), tags = listOf("远端"), favorite = true),
            wallTimeEpochMilli = 1767225600000L
        ))
        replica.applyRemote(SyncChange(
            changeId = UUID.randomUUID().toString(), entityId = "2026-01-01",
            kind = EntityKind.STAMP, deviceId = "remote-device",
            vector = VersionVector.of("remote-device" to 1L),
            payload = StampPayload("2026-01-01", "hope"),
            wallTimeEpochMilli = 1767225600000L
        ))
        // 业务表即事实源：新 Store 实例直接读到物化结果。
        val reopened = Store(context)
        val materialized = reopened.entries.first().single()
        assertEquals(remoteEntryId, materialized.id)
        assertEquals("远端日记", materialized.text)
        assertEquals("远端", materialized.tags)
        assertTrue(materialized.favorite)
        assertEquals(1, materialized.photos.size)
        assertEquals(hash, reopened.snapshot().hashes[materialized.photos.single()])
        assertEquals(mapOf("2026-01-01" to "hope"), reopened.snapshot().stamps)
        // 远端墓碑物化为业务删除。
        replica.applyRemote(SyncChange(
            changeId = UUID.randomUUID().toString(), entityId = remoteEntryId,
            kind = EntityKind.ENTRY, deviceId = "remote-device",
            vector = VersionVector.of("remote-device" to 2L),
            payload = null, wallTimeEpochMilli = 1767225601000L
        ))
        assertTrue(Store(context).entries.first().isEmpty())
        assertTrue(Store(context).openSyncReplica().record(remoteEntryId)!!.isTombstone)
    }

    @Test fun concurrentRemoteEditKeepsConflictAndBusinessPrimary() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val entry = Entry(text = "本地版")
        store.save(entry)
        store.joinSync("space-1", appearanceSync = false, confirmMergeExisting = true)
        val replica = store.openSyncReplica()
        // 远端并发编辑（向量与本地基线互不支配）进入冲突，业务主版本保留本地。
        val outcome = replica.applyRemote(SyncChange(
            changeId = UUID.randomUUID().toString(), entityId = entry.id,
            kind = EntityKind.ENTRY, deviceId = "remote-device",
            vector = VersionVector.of("remote-device" to 1L),
            payload = EntryPayload("远端版", entry.time, entry.zone),
            wallTimeEpochMilli = entry.time
        ))
        assertEquals(io.daytrace.app.sync.ApplyOutcome.CONFLICT, outcome)
        assertEquals("本地版", Store(context).entries.first().single().text)
        val conflicts = Store(context).syncConflicts()
        assertEquals(1, conflicts.size)
        assertEquals(setOf("本地版", "远端版"),
            conflicts.single().versions.map { (it.payload as EntryPayload).text }.toSet())
        try {
            store.favorite(entry.id, true)
            fail("favorite must not implicitly resolve a conflict")
        } catch (_: SyncException.Permanent) {}
        assertFalse(Store(context).entries.first().single().favorite)
        assertEquals(conflicts, Store(context).syncConflicts())
        // 解决冲突选远端版：业务物化 + 新变更入队，冲突清除。
        Store(context).resolveSyncConflict(entry.id,
            EntryPayload("远端版", entry.time, entry.zone), conflicts.single())
        assertEquals("远端版", Store(context).entries.first().single().text)
        assertTrue(Store(context).syncConflicts().isEmpty())
        try {
            store.resolveSyncConflict(entry.id, null, conflicts.single())
            fail("obsolete confirmation must not delete a resolved version")
        } catch (_: SyncException.Transient) {}
        assertEquals("远端版", Store(context).entries.first().single().text)
    }

    @Test fun independentHandlesNoticeJoinAndRejectStalePersist() = runBlocking(Dispatchers.IO) {
        val editor = Store(context)
        val worker = Store(context)
        val row = Entry(text = "original")
        editor.save(row)
        worker.joinSync("space-1", false, true)
        val replica = worker.openSyncReplica()
        editor.save(row.copy(text = "revision"))
        try {
            replica.markPushed(listOf(replica.pendingChanges().first().changeId))
            fail("a second handle advanced the database")
        } catch (_: SyncException.Transient) {}
        assertEquals("revision", worker.entries.first().single().text)
        assertEquals(2, worker.openSyncReplica().pendingChanges().size)
    }

    @Test fun staleEngineCannotUndoBusinessCommit() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val original = Entry(text = "first")
        store.save(original)
        store.joinSync("space-1", false, true)
        val stale = store.openSyncReplica()
        val edited = original.copy(text = "saved during network I/O")
        store.save(edited)
        try {
            stale.markPushed(listOf(stale.pendingChanges().first().changeId))
            fail("stale replica must restart")
        } catch (_: SyncException.Transient) {}
        val restart = Store(context)
        assertEquals(edited, restart.entries.first().single())
        assertEquals(2, restart.openSyncReplica().pendingChanges().size)
    }

    @Test fun tombstoneCannotTargetDraftSlot() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        store.joinSync("space-1", false, false)
        val draft = Entry(text = "still writing")
        store.putDraft(draft)
        try {
            store.openSyncReplica().applyRemote(SyncChange(
                UUID.randomUUID().toString(), "draft", EntityKind.ENTRY, "peer",
                VersionVector.of("peer" to 1L), null, draft.time
            ))
            fail("reserved slot")
        } catch (_: IllegalArgumentException) {}
        assertEquals(draft, Store(context).draft())
    }

    @Test fun draftNeverEntersSyncQueue() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        store.joinSync("space-1", appearanceSync = false, confirmMergeExisting = false)
        val draft = Entry(text = "草稿不进同步")
        store.putDraft(draft)
        store.putDraft(draft.copy(text = "草稿改"))
        assertEquals(0, store.syncStatus().pendingCount)
        assertNull(store.openSyncReplica().record(draft.id))
        // 保存为日记后才产生变更。
        store.save(draft.copy(text = "正式版"))
        assertEquals(1, store.syncStatus().pendingCount)
    }

    @Test fun pausedSyncStillRecordsLocalChanges() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        store.joinSync("space-1", appearanceSync = false, confirmMergeExisting = false)
        store.setSyncEnabled(false)
        store.save(Entry(text = "暂停期间写"))
        // 暂停只停引擎；记录不停，否则版本向量与业务脱节。
        assertEquals(1, store.syncStatus().pendingCount)
        assertFalse(store.syncStatus().enabled)
        store.setSyncEnabled(true)
        assertTrue(store.syncStatus().enabled)
    }

    @Test fun previewOnlyMaterializesThumbWithoutOriginalAndClearCacheIsSafe() =
        runBlocking(Dispatchers.IO) {
            val store = Store(context)
            store.joinSync("space-1", appearanceSync = false, confirmMergeExisting = false)
            val replica = store.openSyncReplica()
            // 远端照片只有缩略图预览暂存，原图留在网盘。
            val photoBytes = pngFile("preview-remote.png", 55).readBytes()
            val hash = sha256Hex(photoBytes)
            val thumbBitmap = android.graphics.Bitmap.createBitmap(
                24, 18, android.graphics.Bitmap.Config.ARGB_8888
            )
            thumbBitmap.eraseColor(android.graphics.Color.rgb(55, 55, 55))
            val thumbBytes = java.io.ByteArrayOutputStream().also { out ->
                check(thumbBitmap.compress(
                    android.graphics.Bitmap.CompressFormat.JPEG, 83, out
                ))
            }.toByteArray()
            replica.putPreview(hash, thumbBytes)
            val remoteEntryId = UUID.randomUUID().toString()
            replica.applyRemote(SyncChange(
                changeId = UUID.randomUUID().toString(), entityId = remoteEntryId,
                kind = EntityKind.ENTRY, deviceId = "remote-device",
                vector = VersionVector.of("remote-device" to 1L),
                payload = EntryPayload(
                    "仅预览日记", 1767225600000L, "Asia/Shanghai",
                    photoHashes = listOf(hash)
                ),
                wallTimeEpochMilli = 1767225600000L
            ))
            val materialized = Store(context).entries.first().single()
            assertEquals("仅预览日记", materialized.text)
            val photoId = materialized.photos.single()
            assertEquals(hash, Store(context).photoHash(photoId))
            assertTrue(store.thumb(photoId).isFile)
            assertFalse("原图不应落本地", store.file(photoId).exists())
            assertEquals(listOf(photoId), store.remoteOnlyPhotoIds())
            assertTrue(store.verify().isEmpty())

            // 本地新照片还没同步：清原图缓存绝不能清它。
            val localId = store.importPhoto(uri(pngFile("local-unsynced.png", 66)), false)
            val localEntry = Entry(text = "本地未同步", photos = listOf(localId))
            store.save(localEntry)
            assertTrue(store.file(localId).isFile)
            val stats = store.photoCacheStats()
            assertEquals(0, stats.clearableOriginalCount)
            assertEquals(1, stats.remoteOnlyCount)
            assertTrue(stats.thumbBytes > 0)
            val (cleared, _) = store.clearOriginalCache()
            assertEquals(0, cleared)
            assertTrue("未同步原图保留", store.file(localId).isFile)

            // 清缩略图只清预览，文字与登记不动。
            val freed = store.clearThumbCache()
            assertTrue(freed > 0)
            assertFalse(store.thumb(photoId).exists())
            assertEquals(
                "仅预览日记",
                Store(context).entries.first()
                    .single { it.id == remoteEntryId }.text
            )
            assertEquals(hash, Store(context).photoHash(photoId))
        }

    @Test fun independentTargetsPersistProgressAndRelayWithoutChangingActiveSpace() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        store.rebindSyncFresh("cloud-a")
        val local = Entry(text = "本机合成记录")
        store.save(local)
        val target = SyncTarget("s3:cloud-b", "s3", "cloud-b", emptyMap(), null, true, 0, null, null)
        val secondary = store.openTargetReplica(target, false)
        val remote = MemoryAdapter()
        val sender = SyncReplica.inMemory("remote")
        val remoteId = UUID.randomUUID().toString()
        sender.upsertEntry(remoteId, EntryPayload("另一台设备", 1767225600000L, "Asia/Shanghai"))
        assertTrue(SyncEngine(sender, expectedSpaceId = target.spaceId).sync(remote).succeeded)
        val transferred = SyncEngine(secondary.replica).sync(remote)
        assertTrue(transferred.errors.toString(), transferred.succeeded)
        assertEquals(1, transferred.pushed)
        assertEquals(1, transferred.pulled)
        assertEquals(1, store.entries.first().size)
        secondary.commit()
        assertEquals("cloud-a", store.syncStatus().spaceId)
        assertEquals(setOf(local.id, remoteId), store.entries.first().map { it.id }.toSet())
        assertEquals(2, store.syncStatus().pendingCount)
        val again = store.openTargetReplica(target, false).replica
        assertTrue(again.pendingChanges().isEmpty())
        assertEquals("cloud-b", again.boundSpaceId())
        assertNull(store.openSyncReplica().indexAnchor())
        assertTrue(again.indexAnchor() != null)
    }

    @Test fun freshPhoneRestoresAppearanceAndProfileWithoutPublishingDefaults() = runBlocking(Dispatchers.IO) {
        val remote = MemoryAdapter()
        val sender = SyncReplica.inMemory("remote")
        val profile = ProfilePayload("合成昵称",
            java.util.Base64.getEncoder().encodeToString(pngFile("sample-avatar.png", 22).readBytes()))
        val appearance = Appearance(2, 1.15f, true, false, "zh-CN")
        sender.localUpsert(SyncReplica.PROFILE_ENTITY_ID, EntityKind.PROFILE, profile)
        sender.localUpsert(SyncReplica.APPEARANCE_ENTITY_ID, EntityKind.APPEARANCE,
            io.daytrace.app.sync.appearancePayload(appearance.values()))
        assertTrue(SyncEngine(sender, expectedSpaceId = "cloud").sync(remote).succeeded)
        val store = Store(context)
        store.rebindSyncFresh("cloud")
        assertEquals(0, store.syncStatus().pendingCount)
        val pulled = SyncEngine(store.openSyncReplica()).pull(remote)
        assertTrue(pulled.errors.toString(), pulled.succeeded)
        assertEquals(2, pulled.pulled)
        assertEquals(profile, Store(context).profilePayload())
        assertEquals(appearance, Store(context).appearance())
        assertTrue(File(context.filesDir, "profile/avatar.img").length() > 0)
        assertEquals(0, store.syncStatus().pendingCount)
    }

    @Test fun rebindClearsPriorAnchorRowsEvenWhenNewSpaceHasNoIndexYet() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        store.rebindSyncFresh("first")
        store.save(Entry(text = "合成记录"))
        assertTrue(SyncEngine(store.openSyncReplica()).sync(MemoryAdapter()).succeeded)
        assertEquals(1, syncRowCount("sync_anchor_entries"))
        store.rebindSyncFresh("second")
        assertEquals(0, syncRowCount("sync_anchor_entries"))
        val second = MemoryAdapter()
        assertTrue(SyncEngine(store.openSyncReplica()).sync(second).succeeded)
        val reopened = Store(context).openSyncReplica()
        assertEquals(1, reopened.indexAnchor()!!.entries.size)
        assertTrue(SyncEngine(reopened).sync(second).succeeded)
    }
}
