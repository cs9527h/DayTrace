package io.daytrace.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock

internal data class Snapshot(
    val entries: List<Entry>,
    val draft: Entry?,
    val hashes: Map<String, String>,
    val stamps: Map<String, String> = emptyMap(),
    /** 外观显式键值（appearance_kv 内容）；备份格式仍写完整外观对象。 */
    val appearance: Map<String, String> = emptyMap()
)

// The framework default handler may delete a corrupt database. Never create a blank
// library in its place: keep the original files and let the UI report the failure.
internal class Database(context: Context) : SQLiteOpenHelper(context, "daytrace.db", null, 2,
    android.database.DatabaseErrorHandler {
        throw android.database.sqlite.SQLiteDatabaseCorruptException("Journal database damaged")
    }
) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA secure_delete=ON", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
    }

    override fun onCreate(db: SQLiteDatabase) {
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
        createSyncTables(db)
    }

    // v1 -> v2 只新增表（邮票/外观事务存储 + 同步状态），不改动任何
    // 既有行：日记/照片/标签/收藏/回收站/草稿原样保留，ID 不替换。
    // 邮票与外观的 SharedPreferences 数据由 Store 首次打开时幂等迁入。
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 1 && newVersion == 2) createSyncTables(db)
        else error("Missing database migration $oldVersion to $newVersion")
    }
}

internal inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    var primary: Throwable? = null
    try {
        val result = block()
        setTransactionSuccessful()
        return result
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        // SQLITE_FULL can roll back automatically. A secondary ROLLBACK error
        // must not replace the actionable failure that caused the rollback.
        try {
            endTransaction()
        } catch (cleanup: Throwable) {
            if (primary == null) throw cleanup
            if (primary !== cleanup) primary.addSuppressed(cleanup)
        }
    }
}

internal fun SQLiteDatabase.read(draft: Boolean): List<Entry> {
    val condition = if (draft) "slot='draft'" else "slot!='draft'"
    val links = mutableMapOf<String, MutableList<String>>()
    rawQuery("SELECT slot,photo FROM links WHERE $condition ORDER BY slot,pos", null).use { c ->
        while (c.moveToNext()) links.getOrPut(c.getString(0)) { mutableListOf() }.add(c.getString(1))
    }
    return rawQuery("""SELECT id,at,body,tags,mood,weather,favorite,deleted,zone,slot
        FROM records WHERE $condition ORDER BY at DESC,id""", null).use { c ->
        buildList {
            while (c.moveToNext()) add(Entry(
                c.getString(0), c.getLong(1), c.getString(2), links[c.getString(9)].orEmpty(),
                c.getString(3), c.getString(4), c.getString(5), c.getInt(6) != 0,
                c.getInt(7) != 0, c.getString(8)
            ))
        }
    }
}

internal fun SQLiteDatabase.write(entry: Entry, draft: Boolean) {
    entry.validate(draft)
    val slot = if (draft) "draft" else entry.id
    if (draft) {
        rawQuery("SELECT id FROM records WHERE slot='draft'", null).use { current ->
            check(!current.moveToFirst() || current.getString(0) == entry.id) { "Another draft exists" }
        }
    }
    delete("records", "slot=?", arrayOf(slot))
    execSQL("INSERT INTO records VALUES (?,?,?,?,?,?,?,?,?,?)", arrayOf<Any>(
        slot, entry.id, entry.time, entry.text, entry.tags, entry.mood, entry.weather,
        if (entry.favorite) 1 else 0, if (entry.deleted) 1 else 0, entry.zone
    ))
    entry.photos.forEachIndexed { pos, id ->
        execSQL("INSERT INTO links VALUES (?,?,?)", arrayOf<Any>(slot, id, pos))
    }
}

internal fun SQLiteDatabase.hashes(): Map<String, String> =
    rawQuery("SELECT id,sha FROM media", null).use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
    }

/** Single process. Database access and publication of new files share one mutex.
 * Long-running image processing and streaming to SAF run outside the mutex. */
class Store internal constructor(context: Context) {
    internal val context = context.applicationContext as android.app.Application
    companion object {
        // 所有句柄指向同一应用数据库。跨句柄的提交和缓存版本发布也需串行。
        private val databaseLock = ReentrantLock()
        @Volatile private var instance: Store? = null
        @Synchronized fun get(context: Context): Store {
            val app = context.applicationContext
            return instance?.takeIf { it.context === app } ?: Store(app).also { instance = it }
        }
    }

    internal val helper = Database(this.context)
    // ReentrantLock 而非协程 Mutex：同步引擎后端在普通线程同步落盘，
    // 必须与业务写入共用同一把锁串行化数据库访问。
    internal val lock get() = databaseLock
    internal val revision = MutableStateFlow(0L)
    private var initialized = false
    /** 是否已加入同步空间（首次打开时由 sync_meta 判定，加入后更新）。 */
    @Volatile internal var syncJoined: Boolean = false
    /** 最近一次已提交的同步状态缓存（lock 保护）；未加入时恒为 null。 */
    private var cachedRevision: String? = null
    internal var lastSyncState: io.daytrace.app.sync.ReplicaState? = null
        get() = field?.takeIf { cachedRevision == helper.writableDatabase.syncMeta("replica_revision") }
        set(value) {
            cachedRevision = helper.writableDatabase.syncMeta("replica_revision")
            field = value
        }
    /** 邮票标记（日期 ISO -> 稳定 ID），事务存储的内存镜像供界面同步读取。 */
    internal val stampsFlow = MutableStateFlow<Map<String, String>>(emptyMap())

    fun file(id: String) = File(context.filesDir, "images/${checkId(id)}")
    fun thumb(id: String) = File(context.filesDir, "thumbs/${checkId(id)}.jpg")

    internal fun marker(id: String) = File(context.filesDir, "pending/${checkId(id)}")

    internal fun publishNew(id: String, image: Prepared, sha: String) {
        val existing = file(id)
        if (existing.exists()) {
            // A matching backup can re-link a surviving original after database loss.
            require(existing.sha() == sha) { "Unregistered original has different content" }
        } else {
            val pending = marker(id)
            check(pending.parentFile!!.mkdirs() || pending.parentFile!!.isDirectory) {
                "Could not create pending directory" }
            check(pending.createNewFile()) { "Unfinished import, restart before retrying" }
        }
        image.publish(this, id)
    }

    internal suspend fun <T> database(block: SQLiteDatabase.() -> T): T =
        withContext(Dispatchers.IO) {
            lock.lock()
            try {
                val db = helper.writableDatabase
                if (!initialized) {
                    // 旧版邮票/外观从 SharedPreferences 幂等迁入事务存储；
                    // 失败整事务回滚、旧偏好原样保留，下次打开重试。
                    db.migrateLegacyPrefs(this@Store)
                    syncJoined = db.syncMeta("space_id") != null
                    stampsFlow.value = db.stampMarksDb()
                    // An empty or replaced database is not proof that a photo is disposable.
                    // Only reclaim unlinked media we registered or marked before publication.
                    // 已加入同步时，未被业务行引用的照片可能仍被冲突版本/outbox
                    // 引用（解决冲突后要恢复），一律保留不回收。
                    val registered = db.hashes().keys
                    if (!syncJoined) {
                        db.execSQL("DELETE FROM media WHERE NOT EXISTS (SELECT 1 FROM links WHERE photo=media.id)")
                    } else {
                        // 已加入：回收未被业务行引用、且不被冲突/outbox
                        // 引用的照片；同步状态读不出时保守保留全部。
                        val protected = runCatching {
                            db.loadReplicaState()?.let { state ->
                                val hashes = mutableSetOf<String>()
                                state.conflicts.values.forEach { conflict ->
                                    conflict.versions.forEach { record ->
                                        (record.payload as? io.daytrace.app.sync.EntryPayload)
                                            ?.let { hashes += it.photoHashes }
                                    }
                                }
                                state.outbox.forEach { change ->
                                    (change.payload as? io.daytrace.app.sync.EntryPayload)
                                        ?.let { hashes += it.photoHashes }
                                }
                                hashes
                            }
                        }.getOrNull()
                        if (protected != null) {
                            val unlinked = db.rawQuery(
                                """SELECT id,sha FROM media WHERE NOT EXISTS
                                   (SELECT 1 FROM links WHERE photo=media.id)""", null
                            ).use { c ->
                                buildList {
                                    while (c.moveToNext()) {
                                        if (c.getString(1) !in protected) add(c.getString(0))
                                    }
                                }
                            }
                            unlinked.forEach { db.delete("media", "id=?", arrayOf(it)) }
                        }
                    }
                    val known = db.hashes().keys
                    val pending = File(context.filesDir, "pending").listFiles().orEmpty()
                    val cleanup = (registered - known) + pending.map { it.name }
                    for (id in cleanup) {
                        if (runCatching { checkId(id) }.isFailure) continue
                        if (id !in known) {
                            file(id).delete()
                            thumb(id).delete()
                        }
                        marker(id).delete()
                    }
                    initialized = true
                } else if (!syncJoined) {
                    // 另一个句柄可能刚完成加入。此后每次业务提交都必须同步记账。
                    syncJoined = db.syncMeta("space_id") != null
                }
                db.block()
            } finally {
                lock.unlock()
            }
        }

    val entries: Flow<List<Entry>> = revision.map { database { read(false) } }

    suspend fun draft(): Entry? = database { read(true).singleOrNull() }

    // 草稿是本机未完成编辑，不进同步（也不进 outbox）；保存为日记时才
    // 产生同步变更。草稿仍随本地备份导出/恢复（空库时）。
    // 基版本与草稿同事务持久化：退出/异常/重启后恢复草稿，
    // 打开时的基版本不丢，保存冲突判定仍然成立。
    suspend fun putDraft(
        entry: Entry?,
        base: io.daytrace.app.sync.DraftBaseState =
            io.daytrace.app.sync.DraftBaseState.Unspecified
    ) = database {
        transaction {
            if (entry == null) {
                execSQL("DELETE FROM records WHERE slot='draft'")
                clearDraftBase()
            } else {
                write(entry, true)
                writeDraftBase(base, entry.id)
            }
        }
    }

    /**
     * 保存日记，带草稿冲突保护：[base] 为打开编辑器时捕获的
     * 基版本。打开后当前版本被远端/其他路径改过且草稿与之
     * 不一致时禁止静默覆盖——已加入同步则草稿并入冲突记录
     * （双方保留，冲突界面处理），未加入则保留草稿槽等待用户
     * 显式选择（[force] 覆盖或放弃）。业务写入、冲突记录与
     * 同步变更日志同一 SQLite 事务。
     */
    suspend fun save(
        entry: Entry,
        base: io.daytrace.app.sync.DraftBaseState =
            io.daytrace.app.sync.DraftBaseState.Unspecified,
        force: Boolean = false
    ): DraftSaveOutcome = database {
        var newState: io.daytrace.app.sync.ReplicaState? = null
        var outcome = DraftSaveOutcome.SAVED
        transaction {
            val sync = SyncTx(this@Store, this)
            val decision = if (force ||
                base == io.daytrace.app.sync.DraftBaseState.Unspecified
            ) {
                io.daytrace.app.sync.DraftSaveDecision.SAVE
            } else {
                val hashesById = hashes()
                val photoHashes = entry.photos.map { photoId ->
                    hashesById[photoId]
                        ?: throw io.daytrace.app.sync.SyncException.Integrity(
                            "草稿引用的照片缺少哈希记录"
                        )
                }
                val draftPayload = io.daytrace.app.sync.entryPayload(
                    entry, photoHashes
                )
                val current = if (sync.active) {
                    sync.currentRecord(entry.id)
                } else {
                    // 未加入同步：以业务行载荷为当前版本判定。
                    read(false).firstOrNull { it.id == entry.id }?.let { row ->
                        io.daytrace.app.sync.VersionedRecord(
                            entityId = entry.id,
                            kind = io.daytrace.app.sync.EntityKind.ENTRY,
                            vector = io.daytrace.app.sync.VersionVector.EMPTY,
                            payload = io.daytrace.app.sync.entryPayload(
                                row,
                                row.photos.map { photoId ->
                                    hashesById[photoId]
                                        ?: throw io.daytrace.app.sync
                                            .SyncException.Integrity(
                                                "日记引用的照片缺少哈希记录"
                                            )
                                }
                            ),
                            lastChangeId = "local",
                            lastDeviceId = "local",
                            wallTimeEpochMilli = 0L
                        )
                    }
                }
                val decided = io.daytrace.app.sync.decideDraftSave(
                    base, current, draftPayload, sync.conflictVersions(entry.id)
                )
                if (decided == io.daytrace.app.sync.DraftSaveDecision.CONFLICT) {
                    if (sync.active &&
                        sync.recordDraftConflict(entry.id, draftPayload, base)
                    ) {
                        outcome = DraftSaveOutcome.CONFLICT_PRESERVED
                        // 草稿并入冲突记录后清草稿槽；主版本保持
                        // 当前版本，冲突界面选保留哪份。
                        delete("records", "slot='draft' AND id=?", arrayOf(entry.id))
                        clearDraftBaseIf(entry.id)
                    } else {
                        outcome = DraftSaveOutcome.CONFLICT_DRAFT_KEPT
                        // 未加入同步：草稿槽保留最新草稿与基版本，
                        // 业务行不动，等用户显式覆盖/放弃。
                        write(entry, true)
                        writeDraftBase(base, entry.id)
                    }
                }
                decided
            }
            when (decision) {
                io.daytrace.app.sync.DraftSaveDecision.SAVE -> {
                    write(entry, false)
                    delete("records", "slot='draft' AND id=?", arrayOf(entry.id))
                    clearDraftBaseIf(entry.id)
                    sync.entries(listOf(entry.id))
                    outcome = DraftSaveOutcome.SAVED
                }
                io.daytrace.app.sync.DraftSaveDecision.ALREADY_CURRENT,
                io.daytrace.app.sync.DraftSaveDecision.UNCHANGED_FROM_BASE -> {
                    // 草稿与当前一致或用户未改：清草稿，保留当前版本。
                    delete("records", "slot='draft' AND id=?", arrayOf(entry.id))
                    clearDraftBaseIf(entry.id)
                    outcome = DraftSaveOutcome.ALREADY_CURRENT
                }
                io.daytrace.app.sync.DraftSaveDecision.CONFLICT -> Unit
            }
            newState = sync.finish()
        }
        if (newState != null) lastSyncState = newState
        revision.value += 1
        if (outcome == DraftSaveOutcome.SAVED) SyncScheduler.enqueueAfterSave(context)
        outcome
    }

    suspend fun favorite(id: String, value: Boolean) = database {
        var newState: io.daytrace.app.sync.ReplicaState? = null
        transaction {
            val sync = SyncTx(this@Store, this)
            execSQL("UPDATE records SET favorite=? WHERE slot=?", arrayOf<Any>(if (value) 1 else 0, checkId(id)))
            sync.entries(listOf(id))
            newState = sync.finish()
        }
        if (newState != null) lastSyncState = newState
        revision.value += 1
        SyncScheduler.enqueueAfterSave(context)
    }

    internal suspend fun replaceTag(old: String, replacement: String, expected: Int): Int = database {
        require(expected >= 0 && old != replacement)
        require(Entry(tags = old).tagList() == listOf(old))
        require(replacement.isEmpty() || Entry(tags = replacement).tagList() == listOf(replacement))
        var newState: io.daytrace.app.sync.ReplicaState? = null
        val changed = transaction {
            val sync = SyncTx(this@Store, this)
            // Collect only metadata before updating. Never mutate an open cursor's result set.
            val updates = mutableMapOf<String, String>()
            rawQuery("""SELECT slot,tags FROM records WHERE deleted=0 AND slot!='draft'
                AND slot NOT IN (SELECT id FROM records WHERE slot='draft') AND tags!=''""", null).use { c ->
                while (c.moveToNext()) {
                    val slot = c.getString(0)
                    val tags = Entry(id = slot, tags = c.getString(1)).tagList()
                    if (old !in tags) continue
                    val merged = tags.map { if (it == old) replacement else it }
                        .filter(String::isNotEmpty).distinct().joinToString(" ")
                    require(merged.toByteArray().size <= 8192) { "Tags too long" }
                    updates[slot] = merged
                }
            }
            check(updates.size == expected) { "Tag selection changed" }
            updates.forEach { (slot, tags) ->
                execSQL("UPDATE records SET tags=? WHERE slot=?", arrayOf(tags, slot))
            }
            // 标签重命名/合并/移除表现为每篇受影响日记的载荷变更。
            sync.entries(updates.keys)
            newState = sync.finish()
            updates.size
        }
        if (newState != null) lastSyncState = newState
        if (changed != 0) {
            revision.value += 1
            SyncScheduler.enqueueAfterSave(context)
        }
        changed
    }

    // 进/出回收站是普通版本变更（trashed 载荷），不是墓碑。
    suspend fun trash(ids: Set<String>, deleted: Boolean) = database {
        var newState: io.daytrace.app.sync.ReplicaState? = null
        transaction {
            val sync = SyncTx(this@Store, this)
            ids.forEach {
                execSQL("UPDATE records SET deleted=? WHERE slot=?",
                    arrayOf<Any>(if (deleted) 1 else 0, checkId(it)))
            }
            sync.entries(ids)
            newState = sync.finish()
        }
        if (newState != null) lastSyncState = newState
        revision.value += 1
        SyncScheduler.enqueueAfterSave(context)
    }

    // 永久删除产生墓碑变更，阻止旧副本/旧备份让记录复活。
    suspend fun purge(ids: Set<String>) = database {
        val candidates = mutableSetOf<String>()
        var newState: io.daytrace.app.sync.ReplicaState? = null
        transaction {
            val sync = SyncTx(this@Store, this)
            val purged = mutableListOf<String>()
            ids.forEach { id ->
                rawQuery("""SELECT photo FROM links JOIN records USING(slot)
                    WHERE slot=? AND deleted=1""", arrayOf(checkId(id))).use { c ->
                    while (c.moveToNext()) candidates.add(c.getString(0))
                }
                if (delete("records", "slot=? AND deleted=1", arrayOf(id)) == 1) purged += id
            }
            sync.entryTombstones(purged)
            // 冲突版本/outbox 仍引用的照片本体保留，解决冲突时可恢复。
            val protected = sync.protectedPhotoHashes()
            candidates.retainAll { id ->
                val sha = rawQuery("SELECT sha FROM media WHERE id=?", arrayOf(id)).use {
                    if (it.moveToFirst()) it.getString(0) else null
                }
                sha !in protected &&
                    delete("media", "id=? AND NOT EXISTS (SELECT 1 FROM links WHERE photo=?)",
                        arrayOf(id, id)) == 1
            }
            newState = sync.finish()
        }
        if (newState != null) lastSyncState = newState
        candidates.forEach { file(it).delete(); thumb(it).delete() }
        revision.value += 1
        SyncScheduler.enqueueAfterSave(context)
    }

    suspend fun importPhoto(uri: Uri, compact: Boolean): String = withContext(Dispatchers.IO) {
        require(uri.scheme == "content") { "Select a document" }
        val work = staging(context)
        try {
            val source = File(work, "input")
            requireNotNull(context.contentResolver.openInputStream(uri)).use {
                it.writeLimited(source, PHOTO_LIMIT)
            }
            val image = prepare(source, compact)
            val id = UUID.randomUUID().toString()
            val sha = image.original.sha()
            database {
                transaction {
                    check(!file(id).exists()) { "Photo identifier collision" }
                    publishNew(id, image, sha)
                    execSQL("INSERT INTO media VALUES(?,?)", arrayOf(id, sha))
                }
            }
            marker(id).delete()
            id
        } finally {
            work.deleteRecursively()
        }
    }

    // A picker result is untrusted. Never open a file:// path with our own UID.
    // Verify before truncating a destination and after the provider closes it.
    internal suspend fun savePhotoCopy(id: String, target: Uri) = withContext(Dispatchers.IO) {
        if (target.scheme != "content" || target.authority.isNullOrBlank())
            throw SecurityException("Expected a document provider")
        val expected = database {
            rawQuery("SELECT sha FROM media WHERE id=?", arrayOf(checkId(id))).use {
                if (!it.moveToFirst()) throw java.io.IOException("Missing photo")
                it.getString(0)
            }
        }
        val original = file(id)
        if (original.length() !in 1..PHOTO_LIMIT || original.sha() != expected)
            throw java.io.IOException("Original failed verification")
        val resolver = context.contentResolver
        val copied = original.inputStream().use { input ->
            resolver.openOutputStream(target, "wt")?.use { input.transfer(it, PHOTO_LIMIT) }
        }
        if (copied != expected || resolver.openInputStream(target)?.use { it.transfer(null, PHOTO_LIMIT) } != expected)
            throw java.io.IOException("Copy could not be verified")
    }

    internal suspend fun snapshot(): Snapshot = database {
        val all = read(false)
        val draft = read(true).singleOrNull()
        val used = (all + listOfNotNull(draft)).flatMapTo(mutableSetOf()) { it.photos }
        val linked = hashes().filterKeys { it in used }
        check(linked.keys == used) { "Missing attachment metadata" }
        Snapshot(all, draft, linked, stampMarksDb(), appearanceValuesDb())
    }

    suspend fun verify(): List<String> = withContext(Dispatchers.IO) {
        snapshot().hashes.filter { (id, expected) ->
            // 仅预览模式：原图在网盘、本地只有缩略图是正常状态，
            // 不算损坏；原图和预览都不在才算缺失。
            if (!file(id).isFile) !thumb(id).isFile
            else runCatching { file(id).sha() }.getOrNull() != expected
        }.keys.toList()
    }

    internal suspend fun merge(snapshot: Snapshot, images: Map<String, Prepared>, expected: Preview): Int =
        database {
            val local = read(false)
            val draft = read(true).singleOrNull()
            val localHashes = hashes()
            val before = Snapshot(local, draft, localHashes, stampMarksDb(), appearanceValuesDb())
            require(snapshot.compare(before, expected.digest) == expected) { "Preview changed" }
            // All import formats, including native restores, use this same checked
            // snapshot while holding the store lock. Do not include unlinked media.
            val linked = (local + listOfNotNull(draft)).flatMapTo(mutableSetOf()) { it.photos }
            check(localHashes.keys.containsAll(linked)) { "Missing attachment metadata" }
            writePreImportBackup(before.copy(hashes = localHashes.filterKeys { it in linked }), images)
            val existing = local.mapTo(mutableSetOf()) { it.id }
            val additions = snapshot.entries.filterNot { it.id in existing || it.id == draft?.id }
            val newDraft = snapshot.draft?.takeIf { expected.emptyTarget }
            val used = (additions + listOfNotNull(newDraft)).flatMapTo(mutableSetOf()) { it.photos }
            // Re-use validated copies to repair missing or damaged originals. Repair is
            // content-identical according to the existing database and never changes a record.
            snapshot.hashes.forEach { (id, sha) ->
                if (localHashes[id] == sha && (!file(id).isFile || !thumb(id).isFile || file(id).sha() != sha)) {
                    images.getValue(id).publish(this@Store, id)
                }
            }
            var newState: io.daytrace.app.sync.ReplicaState? = null
            var stampsChanged = false
            var appearanceChanged = false
            transaction {
                val sync = SyncTx(this@Store, this)
                used.forEach { id ->
                    val sha = snapshot.hashes.getValue(id)
                    val old = localHashes[id]
                    require(old == null || old == sha) { "Conflicting photo identifier" }
                    if (old == null) {
                        publishNew(id, images.getValue(id), sha)
                        execSQL("INSERT INTO media VALUES(?,?)", arrayOf(id, sha))
                    }
                }
                additions.forEach { write(it, false) }
                if (newDraft != null) write(newDraft, true)
                // 邮票只补本地缺失日期、冲突保留本地，与日记同一事务；
                // 失败整批回滚，不再有「日记已合并、邮票未补」的中间态。
                val addedStamps = mutableListOf<String>()
                snapshot.stamps.forEach { (day, stampId) ->
                    if (stampDateOrNull(day) != null && stampIdPattern.matches(stampId) &&
                        insertWithOnConflict("stamps", null,
                            android.content.ContentValues().apply {
                                put("day", day); put("stamp_id", stampId)
                            }, SQLiteDatabase.CONFLICT_IGNORE) != -1L
                    ) addedStamps += day
                }
                stampsChanged = addedStamps.isNotEmpty()
                if (expected.emptyTarget && snapshot.appearance.isNotEmpty()) {
                    replaceAppearanceValuesDb(snapshot.appearance)
                    appearanceChanged = true
                }
                // 备份导入的新增日记/邮票/外观与本地编辑一样产生同步变更；
                // 重复与冲突跳过的条目不产生变更。草稿不进同步。
                sync.entries(additions.map { it.id })
                sync.stamps(addedStamps)
                if (appearanceChanged) sync.appearance()
                newState = sync.finish()
            }
            if (newState != null) lastSyncState = newState
            used.forEach { marker(it).delete() }
            if (stampsChanged) stampsFlow.value = stampMarksDb()
            if (appearanceChanged) mirrorAppearancePrefs()
            revision.value += 1
            if (additions.isNotEmpty() || stampsChanged || appearanceChanged) SyncScheduler.enqueueAfterSave(context)
            additions.size
        }
}
