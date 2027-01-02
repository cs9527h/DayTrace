package io.daytrace.app

import android.content.ContentValues
import android.content.SharedPreferences
import androidx.core.content.edit
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import io.daytrace.app.sync.AppearancePayload
import io.daytrace.app.sync.ProfilePayload
import io.daytrace.app.sync.DraftBase
import io.daytrace.app.sync.DraftBaseState
import io.daytrace.app.sync.DraftSaveDecision
import io.daytrace.app.sync.decideDraftSave
import io.daytrace.app.sync.EntityKind
import io.daytrace.app.sync.EntryPayload
import io.daytrace.app.sync.JoinClassification
import io.daytrace.app.sync.PendingCommit
import io.daytrace.app.sync.PreparedObject
import io.daytrace.app.sync.FileReplicaBackend
import io.daytrace.app.sync.ReplicaBackend
import io.daytrace.app.sync.ReplicaState
import io.daytrace.app.sync.StampPayload
import io.daytrace.app.sync.SyncChange
import io.daytrace.app.sync.SyncCodec
import io.daytrace.app.sync.SyncConflict
import io.daytrace.app.sync.SyncException
import io.daytrace.app.sync.SyncReplica
import io.daytrace.app.sync.VersionVector
import io.daytrace.app.sync.VersionedRecord
import io.daytrace.app.sync.appearancePayload
import io.daytrace.app.sync.classifyJoin
import io.daytrace.app.sync.entryPayload
import io.daytrace.app.sync.payloadEntry
import io.daytrace.app.sync.recordLocalChange
import io.daytrace.app.sync.requireJoinAllowed
import io.daytrace.app.sync.sha256Hex
import io.daytrace.app.sync.stampPayload
import java.io.File
import java.io.FileOutputStream
import java.time.LocalDate
import java.util.UUID

/**
 * 真实业务接入：业务表（records/links/media/stamps/appearance_kv）是唯一
 * 事实源，sync_* 表只存版本信息、变更日志、待同步队列（outbox）、冲突
 * 记录、墓碑、游标与引擎恢复日志，不保存与业务重复的实体主版本载荷。
 * 主版本载荷在需要时由业务表重建（[loadReplicaState]），远端变更应用时
 * 物化回业务表（[materializeBusiness]），两者与 sync 表写入同一事务。
 *
 * 同步默认关闭且从未加入空间时：业务写入不产生任何 sync 行（零队列
 * 膨胀、行为与旧版一致），邮票/外观只是改存事务表。加入空间后本地
 * 变更恒记录（即使暂停自动同步），否则版本向量会与业务数据脱节。
 */

// ---- 建表（v2 新增，onCreate 与 1->2 升级共用） ----

internal fun createSyncTables(db: SQLiteDatabase) {
    db.execSQL("CREATE TABLE stamps (day TEXT PRIMARY KEY NOT NULL, stamp_id TEXT NOT NULL)")
    db.execSQL("CREATE TABLE appearance_kv (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    db.execSQL("CREATE TABLE sync_meta (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    db.execSQL("""CREATE TABLE sync_entities (
        entity_id TEXT PRIMARY KEY NOT NULL, kind TEXT NOT NULL, vector TEXT NOT NULL,
        last_change TEXT NOT NULL, last_device TEXT NOT NULL, wall INTEGER NOT NULL,
        tombstone INTEGER NOT NULL)""")
    db.execSQL("""CREATE TABLE sync_conflicts (
        entity_id TEXT NOT NULL, pos INTEGER NOT NULL, record TEXT NOT NULL,
        PRIMARY KEY(entity_id, pos))""")
    db.execSQL("CREATE TABLE sync_outbox (change_id TEXT PRIMARY KEY NOT NULL, encoded TEXT NOT NULL)")
    db.execSQL("""CREATE TABLE sync_changes (
        change_id TEXT PRIMARY KEY NOT NULL, digest TEXT, remote_digest TEXT,
        applied INTEGER NOT NULL, seen INTEGER NOT NULL)""")
    db.execSQL("""CREATE TABLE sync_acks (
        entity_id TEXT NOT NULL, device_id TEXT NOT NULL,
        PRIMARY KEY(entity_id, device_id))""")
    db.execSQL("CREATE TABLE sync_collected (entity_id TEXT PRIMARY KEY NOT NULL, record TEXT NOT NULL)")
    db.execSQL("""CREATE TABLE sync_prepared (
        key TEXT PRIMARY KEY NOT NULL, digest TEXT NOT NULL, size INTEGER NOT NULL)""")
    db.execSQL("CREATE TABLE sync_pending_deletions (key TEXT PRIMARY KEY NOT NULL)")
    db.execSQL("""CREATE TABLE sync_anchor_entries (
        change_id TEXT PRIMARY KEY NOT NULL, entity_id TEXT NOT NULL, digest TEXT NOT NULL)""")
    db.execSQL("CREATE TABLE sync_anchor_collected (entity_id TEXT PRIMARY KEY NOT NULL)")
}

// ---- sync_meta 与业务小表读写 ----

internal fun SQLiteDatabase.syncMeta(key: String): String? =
    rawQuery("SELECT value FROM sync_meta WHERE key=?", arrayOf(key)).use {
        if (it.moveToFirst()) it.getString(0) else null
    }

internal fun SQLiteDatabase.putSyncMeta(key: String, value: String?) {
    if (value == null) delete("sync_meta", "key=?", arrayOf(key))
    else insertWithOnConflict("sync_meta", null, ContentValues().apply {
        put("key", key); put("value", value)
    }, SQLiteDatabase.CONFLICT_REPLACE)
}

internal fun stampDateOrNull(key: String): LocalDate? =
    runCatching { LocalDate.parse(key) }.getOrNull()?.takeIf { it.toString() == key }

internal fun SQLiteDatabase.stampMarksDb(): Map<String, String> =
    rawQuery("SELECT day,stamp_id FROM stamps ORDER BY day", null).use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
    }

internal fun SQLiteDatabase.appearanceValuesDb(): Map<String, String> =
    rawQuery("SELECT key,value FROM appearance_kv", null).use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
    }

internal fun SQLiteDatabase.profilePayloadDb(): ProfilePayload {
    val values = appearanceValuesDb()
    return ProfilePayload(values["profile_nickname"] ?: "", values["profile_avatar"] ?: "")
}

internal fun SQLiteDatabase.replaceProfileDb(payload: ProfilePayload) {
    delete("appearance_kv", "key IN ('profile_nickname','profile_avatar')", null)
    if (payload.nickname.isNotEmpty()) insertWithOnConflict("appearance_kv", null,
        ContentValues().apply { put("key", "profile_nickname"); put("value", payload.nickname) },
        SQLiteDatabase.CONFLICT_REPLACE)
    if (payload.avatarBase64.isNotEmpty()) insertWithOnConflict("appearance_kv", null,
        ContentValues().apply { put("key", "profile_avatar"); put("value", payload.avatarBase64) },
        SQLiteDatabase.CONFLICT_REPLACE)
}

internal fun SQLiteDatabase.replaceAppearanceValuesDb(values: Map<String, String>) {
    // 只换外观键，个人资料键保留。
    delete("appearance_kv", "key NOT IN ('profile_nickname','profile_avatar')", null)
    Appearance.explicitValues(values).forEach { (key, value) ->
        insertWithOnConflict("appearance_kv", null, ContentValues().apply {
            put("key", key); put("value", value)
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
}

/** 旧版 SharedPreferences 镜像读写：仅作启动缓存与迁移来源，事实源在事务表。 */
internal fun Appearance.Companion.fromPrefs(p: SharedPreferences): Appearance = Appearance(
    p.getInt("dark", 0), p.getFloat("scale", 1f), p.getBoolean("compact", false),
    p.getBoolean("calendar", true), p.getString("language", "zh-CN") ?: "zh-CN"
)

internal fun Appearance.write(p: SharedPreferences) = p.edit {
    putInt("dark", dark)
    putFloat("scale", scale)
    putBoolean("compact", compact)
    putBoolean("calendar", calendar)
    putString("language", language)
}

/** 外观镜像写回旧 SharedPreferences（启动缓存；事实源是 appearance_kv）。 */
internal fun Store.mirrorAppearancePrefs() {
    val appearance = runCatching {
        lock.lock()
        try {
            Appearance.fromValues(helper.writableDatabase.appearanceValuesDb())
        } finally {
            lock.unlock()
        }
    }.getOrNull() ?: return
    appearance.write(context.getSharedPreferences("appearance", Context.MODE_PRIVATE))
}

// ---- 旧版 SharedPreferences 迁移（幂等、失败可重试） ----

/**
 * v0.1.3 邮票（day-stamps：稳定 ID 字符串或旧下标 Int）与外观
 * （appearance：显式键）迁入事务表。整批一个事务：任一失败回滚、
 * 迁移标记不落、旧偏好原样保留，下次打开重试；标记落盘后重复打开
 * 零操作。旧偏好不删除（降级/排障备份），但迁移后永不作为读取源。
 * 已有事务表行优先（INSERT OR IGNORE），不覆盖新数据。未知但格式
 * 合法的邮票 ID 原样保留；非法日期/类型跳过该条，不拖垮整批。
 * 应用锁（privacy）与定时备份（backups）偏好不迁、不进同步。
 */
internal fun SQLiteDatabase.migrateLegacyPrefs(store: Store) {
    val needStamps = syncMeta("stamps_migrated") == null
    val needAppearance = syncMeta("appearance_migrated") == null
    if (!needStamps && !needAppearance) return
    transaction {
        if (needStamps) {
            val prefs = store.context.getSharedPreferences("day-stamps", Context.MODE_PRIVATE)
            for ((key, value) in prefs.all) {
                if (stampDateOrNull(key) == null) continue
                val stampId = when (value) {
                    is String -> value.takeIf { stampIdPattern.matches(it) }
                    is Int -> legacyStampId(value)
                    else -> null
                } ?: continue
                insertWithOnConflict("stamps", null, ContentValues().apply {
                    put("day", key); put("stamp_id", stampId)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            putSyncMeta("stamps_migrated", "1")
        }
        if (needAppearance) {
            val prefs = store.context.getSharedPreferences("appearance", Context.MODE_PRIVATE)
            val all = prefs.all
            val values = mutableMapOf<String, String>()
            (all["dark"] as? Int)?.let { values[Appearance.KEY_DARK] = it.toString() }
            (all["scale"] as? Float)?.let { values[Appearance.KEY_SCALE] = it.toString() }
            (all["compact"] as? Boolean)?.let { values[Appearance.KEY_COMPACT] = it.toString() }
            (all["calendar"] as? Boolean)?.let { values[Appearance.KEY_CALENDAR] = it.toString() }
            (all["language"] as? String)?.let { values[Appearance.KEY_LANGUAGE] = it }
            // 镜像回写的是字符串形式，旧版数字/布尔与新镜像两种都认。
            for (key in Appearance.KEYS) {
                if (key !in values) (all[key] as? String)?.let { values[key] = it }
            }
            values.forEach { (key, value) ->
                insertWithOnConflict("appearance_kv", null, ContentValues().apply {
                    put("key", key); put("value", value)
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
            putSyncMeta("appearance_migrated", "1")
        }
    }
}

// ---- 同步状态加载（主版本载荷由业务表重建） ----

private fun SQLiteDatabase.entryPayloadDb(entryId: String): EntryPayload? {
    val entry = rawQuery(
        "SELECT at,body,tags,mood,weather,favorite,deleted,zone FROM records WHERE slot=?",
        arrayOf(entryId)
    ).use { c ->
        if (!c.moveToFirst()) return null
        Entry(entryId, c.getLong(0), c.getString(1), emptyList(), c.getString(2),
            c.getString(3), c.getString(4), c.getInt(5) != 0, c.getInt(6) != 0, c.getString(7))
    }
    val photos = rawQuery(
        """SELECT links.photo, media.sha FROM links
           LEFT JOIN media ON media.id=links.photo
           WHERE links.slot=? ORDER BY links.pos""", arrayOf(entryId)
    ).use { c ->
        buildList {
            while (c.moveToNext()) {
                if (c.isNull(1)) {
                    throw SyncException.Integrity("日记 $entryId 引用的照片缺少哈希记录")
                }
                add(c.getString(0) to c.getString(1))
            }
        }
    }
    return entryPayload(entry.copy(photos = photos.map { it.first }), photos.map { it.second })
}

/**
 * 由 sync 表 + 业务表重建完整同步状态。未加入空间返回 null。
 * 非墓碑实体在业务表中缺失视为完整性失败（同事务写入下不应发生），
 * 抛错且不修改任何数据，绝不用空状态顶替。
 */
internal fun SQLiteDatabase.loadReplicaState(): ReplicaState? {
    val deviceId = syncMeta("device_id") ?: return null
    val spaceId = syncMeta("space_id") ?: return null
    val appearanceValues = appearanceValuesDb()
    val entities = mutableMapOf<String, VersionedRecord>()
    rawQuery(
        "SELECT entity_id,kind,vector,last_change,last_device,wall,tombstone FROM sync_entities",
        null
    ).use { c ->
        while (c.moveToNext()) {
            val entityId = c.getString(0)
            val kind = EntityKind.valueOf(c.getString(1))
            val tombstone = c.getInt(6) != 0
            val payload = if (tombstone) null else when (kind) {
                EntityKind.ENTRY -> entryPayloadDb(entityId)
                    ?: throw SyncException.Integrity("同步实体 $entityId 在业务表中缺失，拒绝加载")
                EntityKind.STAMP -> {
                    val stampId = rawQuery("SELECT stamp_id FROM stamps WHERE day=?",
                        arrayOf(entityId)).use {
                        if (it.moveToFirst()) it.getString(0) else null
                    } ?: throw SyncException.Integrity("邮票实体 $entityId 在业务表中缺失，拒绝加载")
                    StampPayload(entityId, stampId)
                }
                EntityKind.APPEARANCE -> appearancePayload(appearanceValues)
                EntityKind.PROFILE -> profilePayloadDb()
            }
            entities[entityId] = VersionedRecord(
                entityId, kind, SyncCodec.decodeVector(c.getString(2)), payload,
                c.getString(3), c.getString(4), c.getLong(5)
            )
        }
    }
    val conflicts = mutableMapOf<String, SyncConflict>()
    rawQuery("SELECT entity_id,record FROM sync_conflicts ORDER BY entity_id,pos", null).use { c ->
        val grouped = mutableMapOf<String, MutableList<VersionedRecord>>()
        while (c.moveToNext()) {
            grouped.getOrPut(c.getString(0)) { mutableListOf() } +=
                SyncCodec.decodeRecord(c.getString(1))
        }
        grouped.forEach { (entityId, versions) ->
            require(versions.size >= 2) { "冲突记录版本不足: $entityId" }
            conflicts[entityId] = SyncConflict(
                entityId, versions.first().kind, versions[0], versions[1], versions.drop(2)
            )
        }
    }
    val outbox = rawQuery("SELECT encoded FROM sync_outbox ORDER BY rowid", null).use { c ->
        buildList { while (c.moveToNext()) add(SyncCodec.decodeChange(c.getString(0))) }
    }
    val applied = mutableSetOf<String>()
    val seen = mutableSetOf<String>()
    val appliedDigests = mutableMapOf<String, String>()
    val remoteDigests = mutableMapOf<String, String>()
    rawQuery("SELECT change_id,digest,remote_digest,applied,seen FROM sync_changes", null).use { c ->
        while (c.moveToNext()) {
            val changeId = c.getString(0)
            if (c.getInt(3) != 0) applied += changeId
            if (c.getInt(4) != 0) seen += changeId
            if (!c.isNull(1)) appliedDigests[changeId] = c.getString(1)
            if (!c.isNull(2)) remoteDigests[changeId] = c.getString(2)
        }
    }
    val acks = mutableMapOf<String, MutableSet<String>>()
    rawQuery("SELECT entity_id,device_id FROM sync_acks", null).use { c ->
        while (c.moveToNext()) acks.getOrPut(c.getString(0)) { mutableSetOf() } += c.getString(1)
    }
    val collected = mutableMapOf<String, VersionedRecord>()
    rawQuery("SELECT record FROM sync_collected", null).use { c ->
        while (c.moveToNext()) {
            val record = SyncCodec.decodeRecord(c.getString(0))
            collected[record.entityId] = record
        }
    }
    val prepared = mutableMapOf<String, PreparedObject>()
    rawQuery("SELECT key,digest,size FROM sync_prepared", null).use { c ->
        while (c.moveToNext()) {
            prepared[c.getString(0)] = PreparedObject(c.getString(0), c.getString(1), c.getLong(2))
        }
    }
    val pendingDeletions = rawQuery("SELECT key FROM sync_pending_deletions", null).use { c ->
        buildSet { while (c.moveToNext()) add(c.getString(0)) }
    }
    val anchor = syncMeta("anchor_gen")?.let { generation ->
        val entries = mutableMapOf<String, io.daytrace.app.sync.AnchorEntry>()
        rawQuery("SELECT change_id,entity_id,digest FROM sync_anchor_entries", null).use { c ->
            while (c.moveToNext()) {
                entries[c.getString(0)] =
                    io.daytrace.app.sync.AnchorEntry(c.getString(1), c.getString(2))
            }
        }
        val anchorCollected = rawQuery("SELECT entity_id FROM sync_anchor_collected", null).use { c ->
            buildSet { while (c.moveToNext()) add(c.getString(0)) }
        }
        io.daytrace.app.sync.IndexAnchor(
            generation.toLong(),
            syncMeta("anchor_head") ?: throw SyncException.Integrity("锚点缺少 head 摘要"),
            syncMeta("anchor_plain") ?: throw SyncException.Integrity("锚点缺少 plain 摘要"),
            entries, anchorCollected,
            keyEpoch = syncMeta("anchor_epoch")?.toLong() ?: 1L,
            checkpointSeq = syncMeta("anchor_checkpoint_seq")?.toLong() ?: 0L,
            checkpointDigest = syncMeta("anchor_checkpoint_digest")
        )
    }
    val pendingCommit = syncMeta("pending_commit")?.let { encoded ->
        val parts = encoded.split(";")
        PendingCommit(parts.drop(1).map { SyncCodec.decodeInline(it) }, parts[0].toLong())
    }
    return ReplicaState(
        deviceId = deviceId,
        entities = entities,
        conflicts = conflicts,
        appliedChangeIds = applied,
        seenChangeIds = seen,
        outbox = outbox,
        tombstoneAcks = acks.mapValues { it.value.toSet() },
        boundSpaceId = spaceId,
        indexAnchor = anchor,
        appliedDigests = appliedDigests,
        remoteDigests = remoteDigests,
        preparedObjects = prepared,
        pendingCommit = pendingCommit,
        pendingObjectDeletions = pendingDeletions,
        collectedTombstones = collected,
        pullCursorGeneration = syncMeta("pull_gen")?.toLong() ?: 0L,
        pullCursorSeq = syncMeta("pull_seq")?.toLong() ?: 0L,
        readableMigrationMark = syncMeta("readable_migration")
    )
}

// ---- 同步状态落盘（差分写，调用方持有事务） ----

/**
 * 通用差分写：desired/current 为 key 列值 -> 全部列值，只删/写变化行。
 * current 由调用方内存中的上一份已提交状态推导，不回读全表；
 * [current] 为 null 时（首次写入）才读表对账。
 */
private fun SQLiteDatabase.diffTable(
    table: String,
    keyColumns: List<String>,
    columns: List<String>,
    desired: Map<List<Any?>, List<Any?>>,
    current: Map<List<Any?>, List<Any?>>?
) {
    val currentRows = current ?: run {
        val rows = mutableMapOf<List<Any?>, List<Any?>>()
        rawQuery("SELECT ${columns.joinToString(",")} FROM $table", null).use { c ->
            while (c.moveToNext()) {
                val row = columns.indices.map { i ->
                    when (c.getType(i)) {
                        android.database.Cursor.FIELD_TYPE_INTEGER -> c.getLong(i)
                        android.database.Cursor.FIELD_TYPE_NULL -> null
                        else -> c.getString(i)
                    }
                }
                rows[keyColumns.map { row[columns.indexOf(it)] }] = row
            }
        }
        rows
    }
    val keyWhere = keyColumns.joinToString(" AND ") { "$it=?" }
    for (key in currentRows.keys - desired.keys) {
        delete(table, keyWhere, key.map { it.toString() }.toTypedArray())
    }
    for ((key, row) in desired) {
        if (currentRows[key] == row) continue
        insertWithOnConflict(table, null, ContentValues().apply {
            columns.forEachIndexed { i, column ->
                when (val value = row[i]) {
                    null -> putNull(column)
                    is Long -> put(column, value)
                    is Int -> put(column, value)
                    else -> put(column, value.toString())
                }
            }
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }
}

private fun entityRows(state: ReplicaState) = state.entities.values.associate { record ->
    listOf<Any?>(record.entityId) to listOf<Any?>(
        record.entityId, record.kind.name, SyncCodec.encodeVector(record.vector),
        record.lastChangeId, record.lastDeviceId, record.wallTimeEpochMilli,
        if (record.isTombstone) 1L else 0L
    )
}

private fun conflictRows(state: ReplicaState) = buildMap {
    state.conflicts.values.forEach { conflict ->
        conflict.versions.forEachIndexed { pos, record ->
            put(
                listOf<Any?>(conflict.entityId, pos.toLong()),
                listOf<Any?>(conflict.entityId, pos.toLong(), SyncCodec.encodeRecord(record))
            )
        }
    }
}

private fun changeRows(state: ReplicaState): Map<List<Any?>, List<Any?>> {
    val changeIds = state.appliedChangeIds + state.seenChangeIds +
        state.appliedDigests.keys + state.remoteDigests.keys
    return changeIds.associate { changeId ->
        listOf<Any?>(changeId) to listOf<Any?>(
            changeId, state.appliedDigests[changeId], state.remoteDigests[changeId],
            if (changeId in state.appliedChangeIds) 1L else 0L,
            if (changeId in state.seenChangeIds) 1L else 0L
        )
    }
}

private fun ackRows(state: ReplicaState) = buildMap {
    state.tombstoneAcks.forEach { (entityId, devices) ->
        devices.forEach { device ->
            put(listOf<Any?>(entityId, device), listOf<Any?>(entityId, device))
        }
    }
}

private fun collectedRows(state: ReplicaState) = state.collectedTombstones.values.associate { record ->
    listOf<Any?>(record.entityId) to listOf<Any?>(record.entityId, SyncCodec.encodeRecord(record))
}

private fun preparedRows(state: ReplicaState) = state.preparedObjects.values.associate { prepared ->
    listOf<Any?>(prepared.key) to listOf<Any?>(prepared.key, prepared.digest, prepared.sizeBytes)
}

private fun pendingDeletionRows(state: ReplicaState) = state.pendingObjectDeletions.associate { key ->
    listOf<Any?>(key) to listOf<Any?>(key)
}

private fun anchorEntryRows(state: ReplicaState) =
    (state.indexAnchor?.entries ?: emptyMap()).entries.associate { (changeId, entry) ->
        listOf<Any?>(changeId) to listOf<Any?>(changeId, entry.entityId, entry.objectDigest)
    }

private fun anchorCollectedRows(state: ReplicaState) =
    (state.indexAnchor?.collectedEntityIds ?: emptySet()).associate { entityId ->
        listOf<Any?>(entityId) to listOf<Any?>(entityId)
    }

/**
 * 把状态差分写入 sync 表（不含实体主版本载荷）。[previous] 是上一份
 * 已提交状态：未变化的集合整表跳过，变化集合只写差分行，业务保存
 * 不随同步历史增长而全表扫描。[previous] 为 null 时读表对账。
 * 调用方必须已在事务内，且业务写入与本调用同事务提交。
 */
internal fun SQLiteDatabase.writeReplicaState(state: ReplicaState, previous: ReplicaState?) {
    putSyncMeta("replica_revision", UUID.randomUUID().toString())
    putSyncMeta("device_id", state.deviceId)
    putSyncMeta("space_id", state.boundSpaceId)
    putSyncMeta("pull_gen", state.pullCursorGeneration.toString())
    putSyncMeta("pull_seq", state.pullCursorSeq.toString())
    putSyncMeta("readable_migration", state.readableMigrationMark)
    val anchor = state.indexAnchor
    putSyncMeta("anchor_gen", anchor?.generation?.toString())
    putSyncMeta("anchor_head", anchor?.headDigest)
    putSyncMeta("anchor_plain", anchor?.plainDigest)
    putSyncMeta("anchor_epoch", anchor?.keyEpoch?.toString())
    putSyncMeta("anchor_checkpoint_seq", anchor?.checkpointSeq?.toString())
    putSyncMeta("anchor_checkpoint_digest", anchor?.checkpointDigest)
    putSyncMeta("pending_commit", state.pendingCommit?.let { commit ->
        commit.baseGeneration.toString() +
            commit.changeIds.joinToString("") { ";${SyncCodec.encodeInline(it)}" }
    })
    if (previous?.entities != state.entities) {
        diffTable(
            "sync_entities", listOf("entity_id"),
            listOf("entity_id", "kind", "vector", "last_change", "last_device", "wall", "tombstone"),
            entityRows(state), previous?.let { entityRows(it) }
        )
    }
    if (previous?.conflicts != state.conflicts) {
        diffTable(
            "sync_conflicts", listOf("entity_id", "pos"),
            listOf("entity_id", "pos", "record"),
            conflictRows(state), previous?.let { conflictRows(it) }
        )
    }
    // outbox：删除已推送、追加新入队（rowid 即入队顺序）。
    if (previous?.outbox != state.outbox) {
        val desiredIds = state.outbox.map { it.changeId }.toSet()
        val existingIds = previous?.outbox?.map { it.changeId }?.toSet()
            ?: rawQuery("SELECT change_id FROM sync_outbox", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(0)) }
            }
        for (changeId in existingIds - desiredIds) {
            delete("sync_outbox", "change_id=?", arrayOf(changeId))
        }
        for (change in state.outbox) {
            if (change.changeId !in existingIds) {
                insertWithOnConflict("sync_outbox", null, ContentValues().apply {
                    put("change_id", change.changeId)
                    put("encoded", SyncCodec.encodeChange(change))
                }, SQLiteDatabase.CONFLICT_IGNORE)
            }
        }
    }
    if (previous == null || previous.appliedChangeIds != state.appliedChangeIds ||
        previous.seenChangeIds != state.seenChangeIds ||
        previous.appliedDigests != state.appliedDigests ||
        previous.remoteDigests != state.remoteDigests
    ) {
        diffTable(
            "sync_changes", listOf("change_id"),
            listOf("change_id", "digest", "remote_digest", "applied", "seen"),
            changeRows(state), previous?.let { changeRows(it) }
        )
    }
    if (previous?.tombstoneAcks != state.tombstoneAcks) {
        diffTable(
            "sync_acks", listOf("entity_id", "device_id"),
            listOf("entity_id", "device_id"),
            ackRows(state), previous?.let { ackRows(it) }
        )
    }
    if (previous?.collectedTombstones != state.collectedTombstones) {
        diffTable(
            "sync_collected", listOf("entity_id"), listOf("entity_id", "record"),
            collectedRows(state), previous?.let { collectedRows(it) }
        )
    }
    if (previous?.preparedObjects != state.preparedObjects) {
        diffTable(
            "sync_prepared", listOf("key"), listOf("key", "digest", "size"),
            preparedRows(state), previous?.let { preparedRows(it) }
        )
    }
    if (previous?.pendingObjectDeletions != state.pendingObjectDeletions) {
        diffTable(
            "sync_pending_deletions", listOf("key"), listOf("key"),
            pendingDeletionRows(state), previous?.let { pendingDeletionRows(it) }
        )
    }
    // previous == null 表示整库换入。新空间尚无索引时也必须清理旧空间明细，
    // 否则新索引第一次增量写入后，重启会把两个网盘的条目读成同一个锚点。
    if (previous == null || previous.indexAnchor != state.indexAnchor) {
        diffTable(
            "sync_anchor_entries", listOf("change_id"),
            listOf("change_id", "entity_id", "digest"),
            anchorEntryRows(state), previous?.let { anchorEntryRows(it) }
        )
        diffTable(
            "sync_anchor_collected", listOf("entity_id"), listOf("entity_id"),
            anchorCollectedRows(state), previous?.let { anchorCollectedRows(it) }
        )
    }
}

// ---- 业务写入同事务记录 ----

/**
 * 一次业务事务内的同步记录器。未加入空间时全部无操作（零 sync 行）。
 * 构造时先对账：业务表中存在但无同步实体的日记/邮票（加入后经任何
 * 路径进入的数据）补基线变更，避免版本信息缺口；随后调用方在业务
 * 写入后声明受影响实体，本类按写入后的业务行生成载荷记录变更。
 * [finish] 把状态差分写入 sync 表并返回新状态，调用方在事务提交
 * 成功后才更新 Store 缓存；事务回滚则整份丢弃，业务与日志同进退。
 */
internal class SyncTx(private val store: Store, private val db: SQLiteDatabase) {
    private val replica: SyncReplica?
    private val previous: ReplicaState?

    init {
        if (!store.syncJoined) {
            replica = null
            previous = null
        } else {
            previous = store.lastSyncState ?: db.loadReplicaState()
                ?: throw SyncException.Integrity("已加入同步但同步状态缺失")
            replica = SyncReplica.fromState(previous)
            reconcile()
        }
    }

    val active: Boolean get() = replica != null

    private fun reconcile() {
        val replica = replica ?: return
        val entryIds = db.rawQuery("SELECT slot FROM records WHERE slot!='draft'", null).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }
        for (id in entryIds) {
            if (replica.record(id) == null) {
                db.entryPayloadDb(id)?.let {
                    recordLocalChange(replica, id, EntityKind.ENTRY, it)
                }
            }
        }
        for ((day, stampId) in db.stampMarksDb()) {
            if (replica.record(day) == null) {
                val date = stampDateOrNull(day) ?: continue
                recordLocalChange(replica, day, EntityKind.STAMP, stampPayload(date, stampId))
            }
        }
        val profile = db.profilePayloadDb()
        if (replica.record(SyncReplica.PROFILE_ENTITY_ID) == null &&
            (profile.nickname.isNotEmpty() || profile.avatarBase64.isNotEmpty())
        ) {
            recordLocalChange(
                replica, SyncReplica.PROFILE_ENTITY_ID, EntityKind.PROFILE, profile
            )
        }
        if (db.syncMeta("appearance_sync") == "1" &&
            replica.record(SyncReplica.APPEARANCE_ENTITY_ID) == null &&
            Appearance.explicitValues(db.appearanceValuesDb()).isNotEmpty()
        ) {
            // 无显式外观值时不建基线：空白设备应直接采用远端外观，
            // 而不是以空载荷与远端并发冲突。
            recordLocalChange(
                replica, SyncReplica.APPEARANCE_ENTITY_ID, EntityKind.APPEARANCE,
                appearancePayload(db.appearanceValuesDb())
            )
        }
    }

    /** 记录日记当前业务行（行不存在时忽略，永久删除走 [entryTombstones]）。 */
    fun entries(ids: Collection<String>) {
        val replica = replica ?: return
        for (id in ids) {
            val payload = db.entryPayloadDb(id) ?: continue
            recordLocalChange(replica, id, EntityKind.ENTRY, payload)
        }
    }

    /** 记录日记永久删除墓碑。 */
    fun entryTombstones(ids: Collection<String>) {
        val replica = replica ?: return
        for (id in ids) recordLocalChange(replica, id, EntityKind.ENTRY, null)
    }

    /** 记录邮票当前标记；行不存在表示清除，产生墓碑。 */
    fun stamps(days: Collection<String>) {
        val replica = replica ?: return
        val marks = db.stampMarksDb()
        for (day in days) {
            val date = stampDateOrNull(day) ?: continue
            val stampId = marks[day]
            if (stampId == null) {
                recordLocalChange(replica, day, EntityKind.STAMP, null)
            } else {
                recordLocalChange(replica, day, EntityKind.STAMP, stampPayload(date, stampId))
            }
        }
    }

    /** 记录个人资料（昵称+头像），加入同步后恒同步。 */
    fun profile() {
        val replica = replica ?: return
        val payload = db.profilePayloadDb()
        if (replica.record(SyncReplica.PROFILE_ENTITY_ID) == null &&
            payload.nickname.isEmpty() && payload.avatarBase64.isEmpty()
        ) return
        recordLocalChange(
            replica, SyncReplica.PROFILE_ENTITY_ID, EntityKind.PROFILE, payload
        )
    }

    /** 记录外观（仅外观同步开启时；关闭时外观只存本地）。 */
    fun appearance() {
        val replica = replica ?: return
        if (db.syncMeta("appearance_sync") != "1") return
        if (replica.record(SyncReplica.APPEARANCE_ENTITY_ID) == null &&
            Appearance.explicitValues(db.appearanceValuesDb()).isEmpty()
        ) return
        recordLocalChange(
            replica, SyncReplica.APPEARANCE_ENTITY_ID, EntityKind.APPEARANCE,
            appearancePayload(db.appearanceValuesDb())
        )
    }

    /** 当前主版本（或已回收墓碑），未加入同步时为 null。 */
    fun currentRecord(entityId: String): VersionedRecord? =
        replica?.record(entityId) ?: replica?.collectedTombstone(entityId)

    /** 实体当前冲突全部版本，未加入/无冲突时为空。 */
    fun conflictVersions(entityId: String): List<VersionedRecord> =
        replica?.conflict(entityId)?.versions ?: emptyList()

    /**
     * 草稿冲突落盘（判定为冲突时把草稿并入冲突记录）。
     * 返回是否已作为冲突保留。
     */
    fun recordDraftConflict(
        entityId: String,
        payload: EntryPayload,
        base: DraftBaseState
    ): Boolean = replica?.recordDraftConflict(
        entityId, EntityKind.ENTRY, base, payload
    ) != null

    /** 冲突版本与 outbox 仍引用的照片哈希（本体不得回收）。 */
    fun protectedPhotoHashes(): Set<String> {
        val replica = replica ?: return emptySet()
        val hashes = mutableSetOf<String>()
        replica.conflicts().forEach { conflict ->
            conflict.versions.forEach { record ->
                (record.payload as? EntryPayload)?.let { hashes += it.photoHashes }
            }
        }
        replica.pendingChanges().forEach { change ->
            (change.payload as? EntryPayload)?.let { hashes += it.photoHashes }
        }
        return hashes
    }

    /** 差分落盘并返回新状态；未加入时返回 null。须在业务事务内调用。 */
    fun finish(): ReplicaState? {
        val replica = replica ?: return null
        val state = replica.exportState()
        db.writeReplicaState(state, previous)
        return state
    }
}

// ---- 草稿基版本持久化（与草稿同事务，重启恢复不丢） ----

/** 草稿保存结果：正常保存 / 已是当前内容 / 冲突已保留双方。 */
enum class DraftSaveOutcome {
    SAVED, ALREADY_CURRENT,
    /** 已并入同步冲突记录，双方保留，草稿槽已清。 */
    CONFLICT_PRESERVED,
    /** 未加入同步：草稿槽保留，等待用户显式覆盖/放弃。 */
    CONFLICT_DRAFT_KEPT
}

/** 把基版本状态写入 sync_meta（调用方持有事务）。Unspecified 不动现有记录。 */
internal fun SQLiteDatabase.writeDraftBase(state: DraftBaseState, entryId: String) {
    when (state) {
        DraftBaseState.Unspecified -> Unit
        DraftBaseState.Unknown -> {
            putSyncMeta("draft_base_id", entryId)
            putSyncMeta("draft_base_kind", "unknown")
            putSyncMeta("draft_base_vector", null)
            putSyncMeta("draft_base_digest", null)
        }
        is DraftBaseState.Captured -> {
            val base = state.base
            putSyncMeta("draft_base_id", entryId)
            if (base == null) {
                putSyncMeta("draft_base_kind", "new")
                putSyncMeta("draft_base_vector", null)
                putSyncMeta("draft_base_digest", null)
            } else {
                putSyncMeta("draft_base_kind", "base")
                putSyncMeta(
                    "draft_base_vector", SyncCodec.encodeVector(base.vector)
                )
                putSyncMeta("draft_base_digest", base.payloadDigest)
            }
        }
    }
}

/** 读取已持久化的基版本；无记录或与条目不匹配返回 null。 */
internal fun SQLiteDatabase.readDraftBase(entryId: String): DraftBaseState? {
    if (syncMeta("draft_base_id") != entryId) return null
    return when (syncMeta("draft_base_kind")) {
        "unknown" -> DraftBaseState.Unknown
        "new" -> DraftBaseState.Captured(null)
        "base" -> {
            val vector = syncMeta("draft_base_vector") ?: return null
            val digest = syncMeta("draft_base_digest") ?: return null
            DraftBaseState.Captured(
                DraftBase(entryId, SyncCodec.decodeVector(vector), digest)
            )
        }
        else -> null
    }
}

/** 仅当基版本属于该条目时清除，避免误清其他草稿的基版本。 */
internal fun SQLiteDatabase.clearDraftBaseIf(entryId: String) {
    if (syncMeta("draft_base_id") == entryId) clearDraftBase()
}

/** 清除基版本记录（草稿保存/放弃/冲突保留后）。 */
internal fun SQLiteDatabase.clearDraftBase() {
    putSyncMeta("draft_base_id", null)
    putSyncMeta("draft_base_kind", null)
    putSyncMeta("draft_base_vector", null)
    putSyncMeta("draft_base_digest", null)
}

/**
 * 打开编辑器时捕获基版本：
 * - 恢复已有草稿：用随草稿持久化的基版本；旧版本遗留草稿无
 *   记录时为 [DraftBaseState.Unknown]（保存时按冲突保护）；
 * - 新打开已有日记：以当前同步记录（或业务载荷）为基；
 * - 新建日记：基为 null。
 */
internal suspend fun Store.captureDraftBase(entry: Entry): DraftBaseState = database {
    val draftId = rawQuery("SELECT id FROM records WHERE slot='draft'", null).use {
        if (it.moveToFirst()) it.getString(0) else null
    }
    if (draftId == entry.id) {
        return@database readDraftBase(entry.id) ?: DraftBaseState.Unknown
    }
    if (syncJoined) {
        val state = lastSyncState ?: loadReplicaState()
        val record = state?.entities?.get(entry.id)
            ?: state?.collectedTombstones?.get(entry.id)
        if (record != null) {
            return@database DraftBaseState.Captured(DraftBase.of(record))
        }
    }
    val payload = entryPayloadDb(entry.id)
    if (payload != null) {
        DraftBaseState.Captured(DraftBase.ofPayload(entry.id, payload))
    } else {
        DraftBaseState.Captured(null)
    }
}

// ---- 远端变更物化回业务表 ----

private fun Store.syncBlobDir(): File = File(context.filesDir, "sync-blobs")
internal fun Store.syncBlobFile(hash: String): File = File(syncBlobDir(), hash)
internal fun Store.syncThumbDir(): File = File(context.filesDir, "sync-thumbs")
internal fun Store.syncThumbFile(hash: String): File =
    File(syncThumbDir(), "$hash.jpg")

/**
 * 把状态机主版本物化进业务表（引擎后端 persist 内、与 sync 表同事务）。
 * 只处理状态中存在的实体：墓碑删业务行、存活版本 upsert；业务表中
 * 无对应实体的行绝不删除（防数据丢失，缺口由 SyncTx 对账补基线）。
 * 照片按哈希解析：已有 media 复用其 ID，否则用暂存 blob 物化新照片；
 * blob 缺失抛完整性失败整事务回滚。返回待删 pending 标记的照片 ID。
 */
internal fun SQLiteDatabase.materializeBusiness(
    store: Store, state: ReplicaState, previous: ReplicaState
): List<String> {
    val markers = mutableListOf<String>()
    val appearanceSync = syncMeta("appearance_sync") == "1"
    for (record in state.entities.values) {
        // 上传日志和 ACK 不涉及正文，不能对每一笔元数据重写全部日记。
        if (record == previous.entities[record.entityId]) continue
        when (record.kind) {
            EntityKind.ENTRY -> {
                // 删除也必须验证实体 ID，保留的 draft 槽永不属于同步协议。
                checkId(record.entityId)
                if (record.isTombstone) {
                    delete("records", "slot=?", arrayOf(record.entityId))
                } else {
                    val payload = record.payload as EntryPayload
                    if (entryPayloadDb(record.entityId) == payload) continue
                    val hashesById = hashes()
                    val idByHash = hashesById.entries
                        .groupBy({ it.value }, { it.key })
                        .mapValues { it.value.min() }
                    val photoIds = payload.photoHashes.map { hash ->
                        idByHash[hash] ?: run {
                            val blob = store.syncBlobFile(hash)
                            if (!blob.isFile || blob.sha() != hash) {
                                // 仅预览模式：原图留在网盘，本地只
                                // 落缩略图预览 + 哈希登记，点开再
                                // 下载原图。预览缺失/损坏仍拒绝应用，
                                // 不生成看不见图的空日记。
                                val preview = store.syncThumbFile(hash)
                                val bounds = android.graphics.BitmapFactory
                                    .Options().apply { inJustDecodeBounds = true }
                                if (preview.isFile) {
                                    android.graphics.BitmapFactory
                                        .decodeFile(preview.path, bounds)
                                }
                                if (!preview.isFile || bounds.outWidth <= 0 ||
                                    bounds.outHeight <= 0 ||
                                    bounds.outMimeType != "image/jpeg"
                                ) {
                                    throw SyncException.Integrity(
                                        "远端日记引用的照片本体缺失，拒绝应用: $hash"
                                    )
                                }
                                val previewId = UUID.randomUUID().toString()
                                val thumbTarget = store.thumb(previewId)
                                thumbTarget.parentFile!!.mkdirs()
                                val tmp = File(
                                    thumbTarget.parentFile,
                                    ".tmp-$previewId"
                                )
                                try {
                                    preview.copyTo(tmp, overwrite = true)
                                    check(tmp.renameTo(thumbTarget)) {
                                        "无法保存照片预览"
                                    }
                                } finally {
                                    tmp.delete()
                                }
                                insertWithOnConflict(
                                    "media", null, ContentValues().apply {
                                        put("id", previewId); put("sha", hash)
                                    }, SQLiteDatabase.CONFLICT_ABORT
                                )
                                return@run previewId
                            }
                            val id = UUID.randomUUID().toString()
                            val work = File(store.context.cacheDir, "sync-materialize-$id")
                            try {
                                blob.copyTo(work, overwrite = true)
                                val image = prepare(work, false)
                                store.publishNew(id, image, hash)
                                insertWithOnConflict("media", null, ContentValues().apply {
                                    put("id", id); put("sha", hash)
                                }, SQLiteDatabase.CONFLICT_ABORT)
                                markers += id
                                id
                            } finally {
                                work.delete()
                                File(work.path + ".thumb").delete()
                            }
                        }
                    }
                    val entry = payloadEntry(record.entityId, payload, photoIds)
                    entry.validate(draft = false)
                    write(entry, draft = false)
                }
            }
            EntityKind.STAMP -> {
                val date = stampDateOrNull(record.entityId)
                if (date == null || (!record.isTombstone &&
                    (record.payload as StampPayload).dateIso != date.toString())) {
                    throw SyncException.Integrity("邮票日期与实体不一致")
                }
                if (record.isTombstone) {
                    delete("stamps", "day=?", arrayOf(record.entityId))
                } else {
                    val payload = record.payload as StampPayload
                    if (stampMarksDb()[payload.dateIso] != payload.stampId) {
                        insertWithOnConflict("stamps", null, ContentValues().apply {
                            put("day", payload.dateIso); put("stamp_id", payload.stampId)
                        }, SQLiteDatabase.CONFLICT_REPLACE)
                    }
                }
            }
            EntityKind.PROFILE -> {
                if (record.entityId != SyncReplica.PROFILE_ENTITY_ID)
                    throw SyncException.Integrity("未知个人资料实体")
                val payload = if (record.isTombstone) ProfilePayload()
                    else record.payload as ProfilePayload
                if (profilePayloadDb() != payload) {
                    replaceProfileDb(payload)
                    if (payload.avatarBase64.isNotEmpty()) {
                        val bytes = android.util.Base64.decode(payload.avatarBase64, android.util.Base64.DEFAULT)
                        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                            throw SyncException.Integrity("远端头像损坏，拒绝应用")
                        }
                    }
                }
            }
            EntityKind.APPEARANCE -> {
                if (record.entityId != SyncReplica.APPEARANCE_ENTITY_ID)
                    throw SyncException.Integrity("未知外观实体")
                if (!appearanceSync) continue
                val desired = if (record.isTombstone) emptyMap()
                    else Appearance.explicitValues((record.payload as AppearancePayload).values)
                if (appearanceValuesDb() != desired) replaceAppearanceValuesDb(desired)
            }
        }
    }
    return markers
}

// ---- Store 对外同步 API（无界面入口，默认关闭） ----

/** 同步状态摘要（设置界面/诊断用；不含正文与密钥）。 */
internal data class SyncStatus(
    val joined: Boolean,
    val spaceId: String?,
    val deviceId: String?,
    val enabled: Boolean,
    val appearanceSync: Boolean,
    val pendingCount: Int,
    val conflictCount: Int
)

internal suspend fun Store.syncStatus(): SyncStatus = database {
    SyncStatus(
        joined = syncMeta("space_id") != null,
        spaceId = syncMeta("space_id"),
        deviceId = syncMeta("device_id"),
        enabled = syncMeta("sync_enabled") == "1",
        appearanceSync = syncMeta("appearance_sync") == "1",
        pendingCount = rawQuery("SELECT COUNT(*) FROM sync_outbox", null).use {
            if (it.moveToFirst()) it.getInt(0) else 0
        },
        conflictCount = rawQuery(
            "SELECT COUNT(DISTINCT entity_id) FROM sync_conflicts", null
        ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    )
}

/**
 * 加入同步空间。空白库直接加入；已有数据须 [confirmMergeExisting]
 * 确认后把现有日记/邮票（及可选外观）作为基线变更入队；旧参与设备
 * 恢复参与不重生成基线；已绑定其他空间恒拒绝。整批一个事务，
 * 失败不留半加入状态。本方法不接真实账号、不联网。
 */
internal suspend fun Store.joinSync(
    spaceId: String,
    appearanceSync: Boolean,
    confirmMergeExisting: Boolean
): JoinClassification = database {
    var classification: JoinClassification? = null
    var newState: ReplicaState? = null
    transaction {
        val bound = syncMeta("space_id")
        val hasData = rawQuery("SELECT COUNT(*) FROM records", null).use {
            it.moveToFirst() && it.getInt(0) > 0
        } || stampMarksDb().isNotEmpty() || appearanceValuesDb().isNotEmpty()
        val kind = classifyJoin(hasData, bound, spaceId)
        requireJoinAllowed(kind, confirmMergeExisting)
        classification = kind
        putSyncMeta("appearance_sync", if (appearanceSync) "1" else "0")
        putSyncMeta("sync_enabled", "1")
        if (kind == JoinClassification.RETURNING_DEVICE) {
            // 恢复参与：状态已在库中；外观同步新开启时补一条外观变更。
            val state = loadReplicaState()
                ?: throw SyncException.Integrity("旧参与设备同步状态缺失")
            val replica = SyncReplica.fromState(state)
            if (appearanceSync && Appearance.explicitValues(appearanceValuesDb()).isNotEmpty()) {
                recordLocalChange(
                    replica, SyncReplica.APPEARANCE_ENTITY_ID, EntityKind.APPEARANCE,
                    appearancePayload(appearanceValuesDb())
                )
            }
            val updated = replica.exportState()
            writeReplicaState(updated, state)
            newState = updated
        } else {
            val deviceId = syncMeta("device_id") ?: UUID.randomUUID().toString()
            val replica = SyncReplica.fromState(ReplicaState(deviceId = deviceId))
            replica.bindSpace(spaceId)
            // 基线：现有业务数据逐条入队，ID 原样保留不替换。
            read(false).forEach { entry ->
                entryPayloadDb(entry.id)?.let { payload ->
                    recordLocalChange(replica, entry.id, EntityKind.ENTRY, payload)
                }
            }
            stampMarksDb().forEach { (day, stampId) ->
                stampDateOrNull(day)?.let { date ->
                    recordLocalChange(replica, day, EntityKind.STAMP, stampPayload(date, stampId))
                }
            }
            profilePayloadDb().takeIf {
                it.nickname.isNotEmpty() || it.avatarBase64.isNotEmpty()
            }?.let {
                recordLocalChange(replica, SyncReplica.PROFILE_ENTITY_ID, EntityKind.PROFILE, it)
            }
            if (appearanceSync && Appearance.explicitValues(appearanceValuesDb()).isNotEmpty()) {
                recordLocalChange(
                    replica, SyncReplica.APPEARANCE_ENTITY_ID, EntityKind.APPEARANCE,
                    appearancePayload(appearanceValuesDb())
                )
            }
            val state = replica.exportState()
            writeReplicaState(state, null)
            newState = state
        }
    }
    syncJoined = true
    if (newState != null) lastSyncState = newState
    classification!!
}

/**
 * 降级到全新明文空间：旧远端残缺/读不完整时，本机日记原样保留，
 * 同步状态重置为新空间基线并逐条入队上传；旧空间远端不动。
 */
internal suspend fun Store.rebindSyncFresh(spaceId: String) = database {
    var newState: ReplicaState? = null
    transaction {
        val deviceId = syncMeta("device_id") ?: UUID.randomUUID().toString()
        val replica = SyncReplica.fromState(ReplicaState(deviceId = deviceId))
        replica.bindSpace(spaceId)
        read(false).forEach { entry ->
            entryPayloadDb(entry.id)?.let { payload ->
                recordLocalChange(replica, entry.id, EntityKind.ENTRY, payload)
            }
        }
        stampMarksDb().forEach { (day, stampId) ->
            stampDateOrNull(day)?.let { date ->
                recordLocalChange(replica, day, EntityKind.STAMP, stampPayload(date, stampId))
            }
        }
        profilePayloadDb().takeIf {
            it.nickname.isNotEmpty() || it.avatarBase64.isNotEmpty()
        }?.let {
            recordLocalChange(replica, SyncReplica.PROFILE_ENTITY_ID, EntityKind.PROFILE, it)
        }
        putSyncMeta("appearance_sync", "1")
        val settings = Appearance.explicitValues(appearanceValuesDb())
        if (settings.isNotEmpty()) {
            recordLocalChange(replica, SyncReplica.APPEARANCE_ENTITY_ID,
                EntityKind.APPEARANCE, appearancePayload(settings))
        }
        putSyncMeta("sync_enabled", "1")
        val state = replica.exportState()
        writeReplicaState(state, null)
        newState = state
    }
    syncJoined = true
    lastSyncState = newState
}

/** 暂停/恢复自动同步。加入后本地变更恒记录，暂停只停引擎运行。 */
internal suspend fun Store.setSyncEnabled(enabled: Boolean) = database {
    check(syncMeta("space_id") != null) { "尚未加入同步空间" }
    putSyncMeta("sync_enabled", if (enabled) "1" else "0")
}

/** 开关外观同步；开启时立即把当前外观作为变更入队（已加入时）。 */
internal suspend fun Store.setAppearanceSync(enabled: Boolean) = database {
    var newState: ReplicaState? = null
    transaction {
        putSyncMeta("appearance_sync", if (enabled) "1" else "0")
        if (enabled && syncJoined) {
            val sync = SyncTx(this@setAppearanceSync, this)
            sync.appearance()
            newState = sync.finish()
        }
    }
    if (newState != null) lastSyncState = newState
}

/**
 * 打开绑定业务存储的状态机供同步引擎使用（同一时间只允许一个
 * 引擎实例持有，调用方保证）。每次状态变更经后端在
 * 单个 SQLite 事务内同时写 sync 表并物化业务表；落盘失败抛错，
 * 调用方须丢弃本状态机、重新打开后再重试（内存不领先于存储）。
 */
internal suspend fun Store.openSyncReplica(): SyncReplica = database {
    check(syncJoined) { "尚未加入同步空间" }
    val state = lastSyncState ?: loadReplicaState()
        ?: throw SyncException.Integrity("同步状态缺失")
    lastSyncState = state
    SyncReplica.fromState(state, StoreReplicaBackend(this@openSyncReplica, state))
}

/** 待用户解决的同步冲突（全部保留版本）。未加入时为空。 */
internal suspend fun Store.syncConflicts(): List<SyncConflict> = database {
    if (!syncJoined) emptyList()
    else (lastSyncState ?: loadReplicaState())?.conflicts?.values?.toList() ?: emptyList()
}

/** 以选定载荷解决冲突（null 确认删除），业务物化与队列同事务。 */
internal suspend fun Store.resolveSyncConflict(
    entityId: String, payload: io.daytrace.app.sync.SyncPayload?, displayed: SyncConflict
) {
    val replica = openSyncReplica()
    if (replica.conflict(entityId) != displayed) {
        throw SyncException.Transient("待解决的版本已变更，请刷新后重新选择")
    }
    replica.resolveConflict(entityId, payload)
    SyncScheduler.enqueueAfterSave(context)
}

/** 引擎后端：状态落盘 = sync 表差分 + 业务物化，同一事务。 */
internal class StoreReplicaBackend(
    private val store: Store,
    initial: ReplicaState
) : ReplicaBackend {
    // 本后端自己上一份已提交状态（差分基准）；不借用 Store 缓存，
    // 避免引擎运行期间业务写入的变更被差分误删。
    private var lastPersisted: ReplicaState = initial
    override fun persist(state: ReplicaState) {
        store.lock.lock()
        try {
            val db = store.helper.writableDatabase
            val contentChanged = state.entities != lastPersisted.entities
            val profileChanged = state.entities[SyncReplica.PROFILE_ENTITY_ID] !=
                lastPersisted.entities[SyncReplica.PROFILE_ENTITY_ID]
            var markers: List<String> = emptyList()
            db.transaction {
                // 网络请求不持锁，期间保存、导入、另一轮同步都可能推进版本。
                // 在业务表和同步表写入前验证同一个事务快照，失败须重开副本。
                if (store.lastSyncState !== lastPersisted) {
                    throw SyncException.Transient("本地同步状态已更新，请重新同步")
                }
                if (contentChanged) markers = db.materializeBusiness(store, state, lastPersisted)
                db.writeReplicaState(state, lastPersisted)
            }
            store.lastSyncState = state
            lastPersisted = state
            if (!contentChanged) return
            markers.forEach { store.marker(it).delete() }
            if (profileChanged) store.mirrorProfile(db.profilePayloadDb())
            store.stampsFlow.value = db.stampMarksDb()
            store.revision.value += 1
            store.mirrorAppearancePrefs()
        } finally {
            store.lock.unlock()
        }
    }

    override fun putBlob(bytes: ByteArray): String {
        require(bytes.size.toLong() in 1..PHOTO_LIMIT) { "附件大小非法" }
        val hash = sha256Hex(bytes)
        if (hasBlob(hash)) return hash
        val dir = store.syncBlobDir()
        check(dir.mkdirs() || dir.isDirectory) { "无法创建同步暂存目录" }
        val target = store.syncBlobFile(hash)
        val tmp = File(dir, ".tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            check(tmp.renameTo(target) || target.isFile) { "无法暂存附件本体" }
        } finally {
            tmp.delete()
        }
        return hash
    }

    override fun hasBlob(hash: String): Boolean {
        require(io.daytrace.app.sync.isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        if (store.syncBlobFile(hash).isFile) return true
        store.lock.lock()
        try {
            val mediaId = store.helper.writableDatabase.rawQuery(
                "SELECT id FROM media WHERE sha=? ORDER BY id LIMIT 1", arrayOf(hash)
            ).use { if (it.moveToFirst()) it.getString(0) else null }
            // 只有登记没有本体文件时视为缺失，引擎会重新下载暂存。
            return mediaId != null && store.file(mediaId).isFile
        } finally {
            store.lock.unlock()
        }
    }

    override fun getBlob(hash: String): ByteArray? {
        require(io.daytrace.app.sync.isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val mediaId = store.lock.let {
            it.lock()
            try {
                store.helper.writableDatabase.rawQuery(
                    "SELECT id FROM media WHERE sha=? ORDER BY id LIMIT 1", arrayOf(hash)
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            } finally {
                it.unlock()
            }
        }
        if (mediaId != null) {
            val file = store.file(mediaId)
            if (file.isFile) return file.readBytes()
        }
        val staged = store.syncBlobFile(hash)
        return if (staged.isFile) staged.readBytes() else null
    }

    private fun blobSourceFile(hash: String): File? {
        val mediaId = store.lock.let {
            it.lock()
            try {
                store.helper.writableDatabase.rawQuery(
                    "SELECT id FROM media WHERE sha=? ORDER BY id LIMIT 1",
                    arrayOf(hash)
                ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            } finally {
                it.unlock()
            }
        }
        if (mediaId != null) {
            val file = store.file(mediaId)
            if (file.isFile) return file
        }
        val staged = store.syncBlobFile(hash)
        return if (staged.isFile) staged else null
    }

    override fun openBlobStream(hash: String): java.io.InputStream? {
        require(io.daytrace.app.sync.isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val file = blobSourceFile(hash) ?: return null
        return java.io.FileInputStream(file)
    }

    override fun blobSize(hash: String): Long? {
        require(io.daytrace.app.sync.isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return blobSourceFile(hash)?.length()
    }

    override fun putBlobStream(
        input: java.io.InputStream,
        expectedHash: String
    ): String {
        require(io.daytrace.app.sync.isSha256Hex(expectedHash)) {
            "blob 哈希非法: $expectedHash"
        }
        val dir = store.syncBlobDir()
        check(dir.mkdirs() || dir.isDirectory) { "无法创建同步暂存目录" }
        val target = store.syncBlobFile(expectedHash)
        val tmp = File(dir, ".tmp-${UUID.randomUUID()}")
        try {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            var size = 0L
            FileOutputStream(tmp).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                    size += read
                    require(size in 1..PHOTO_LIMIT) { "附件大小非法" }
                }
                out.flush()
                out.fd.sync()
            }
            require(size in 1..PHOTO_LIMIT) { "附件大小非法" }
            if (digest.digest().joinToString("") { "%02x".format(it) } != expectedHash) {
                throw SyncException.Integrity(
                    "附件流哈希不符，已丢弃不入本地: $expectedHash"
                )
            }
            if (!target.isFile) {
                check(tmp.renameTo(target) || target.isFile) { "无法暂存附件本体" }
            }
            return expectedHash
        } finally {
            tmp.delete()
        }
    }

    override fun blobHashes(): Set<String> {
        val hashes = mutableSetOf<String>()
        store.syncBlobDir().listFiles()?.forEach { file ->
            if (file.isFile && io.daytrace.app.sync.isSha256Hex(file.name)) hashes += file.name
        }
        store.lock.lock()
        try {
            store.helper.writableDatabase.rawQuery("SELECT DISTINCT sha FROM media", null).use { c ->
                while (c.moveToNext()) hashes += c.getString(0)
            }
        } finally {
            store.lock.unlock()
        }
        return hashes
    }

    // ---- 缩略图预览（仅预览模式：原图在网盘，本地只存预览） ----

    private fun mediaIdForHash(hash: String): String? {
        store.lock.lock()
        try {
            return store.helper.writableDatabase.rawQuery(
                "SELECT id FROM media WHERE sha=? ORDER BY id LIMIT 1",
                arrayOf(hash)
            ).use { if (it.moveToFirst()) it.getString(0) else null }
        } finally {
            store.lock.unlock()
        }
    }

    override fun hasPreview(hash: String): Boolean {
        require(io.daytrace.app.sync.isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        if (store.syncThumbFile(hash).isFile) return true
        val mediaId = mediaIdForHash(hash) ?: return false
        return store.thumb(mediaId).isFile
    }

    override fun putPreview(hash: String, bytes: ByteArray) {
        require(io.daytrace.app.sync.isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        require(bytes.isNotEmpty() && bytes.size <= 2 * 1024 * 1024) {
            "预览大小非法"
        }
        if (hasPreview(hash)) return
        val dir = store.syncThumbDir()
        check(dir.mkdirs() || dir.isDirectory) { "无法创建预览暂存目录" }
        val target = store.syncThumbFile(hash)
        val tmp = File(dir, ".tmp-${UUID.randomUUID()}")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.fd.sync()
            }
            check(tmp.renameTo(target) || target.isFile) { "无法暂存照片预览" }
        } finally {
            tmp.delete()
        }
    }

    override fun getPreview(hash: String): ByteArray? {
        require(io.daytrace.app.sync.isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val staged = store.syncThumbFile(hash)
        if (staged.isFile) return staged.readBytes()
        val mediaId = mediaIdForHash(hash) ?: return null
        val thumb = store.thumb(mediaId)
        return if (thumb.isFile) thumb.readBytes() else null
    }
}

// ---- 邮票与外观的业务 API（事务存储） ----

/** 全部邮票标记（日期 ISO -> 稳定 ID），界面同步读取。 */
internal fun Store.stampMarks(): Map<String, String> = stampsFlow.value

/** 设置/清除某天邮票标记，与同步变更同一事务。 */
internal suspend fun Store.setStamp(day: LocalDate, stampId: String?) = database {
    require(stampId == null || stampIdPattern.matches(stampId)) { "邮票 ID 非法" }
    var newState: ReplicaState? = null
    transaction {
        val sync = SyncTx(this@setStamp, this)
        if (stampId == null) {
            delete("stamps", "day=?", arrayOf(day.toString()))
        } else {
            insertWithOnConflict("stamps", null, ContentValues().apply {
                put("day", day.toString()); put("stamp_id", stampId)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
        sync.stamps(listOf(day.toString()))
        newState = sync.finish()
    }
    if (newState != null) lastSyncState = newState
    stampsFlow.value = stampMarksDb()
    SyncScheduler.enqueueAfterSave(context)
}

/** 当前外观（事务存储为事实源，缺失键用默认）。 */
internal suspend fun Store.appearance(): Appearance = database {
    Appearance.fromValues(appearanceValuesDb())
}

/** 保存外观：事务表 + 同步变更同事务提交后，再更新启动镜像。 */
internal suspend fun Store.setAppearance(appearance: Appearance) {
    database {
        var newState: ReplicaState? = null
        transaction {
            val sync = SyncTx(this@setAppearance, this)
            replaceAppearanceValuesDb(appearance.values())
            sync.appearance()
            newState = sync.finish()
        }
        if (newState != null) lastSyncState = newState
    }
    mirrorAppearancePrefs()
    SyncScheduler.enqueueAfterSave(context)
}

/** 仅在业务事务成功后更新界面缓存。 */
internal fun Store.mirrorProfile(payload: ProfilePayload) {
    val avatar = File(context.filesDir, "profile/avatar.img")
    if (payload.avatarBase64.isEmpty()) {
        if (avatar.exists()) check(avatar.delete())
    } else {
        val bytes = android.util.Base64.decode(payload.avatarBase64, android.util.Base64.DEFAULT)
        avatar.parentFile?.mkdirs()
        val temp = File(avatar.parentFile, "sync-avatar.tmp")
        temp.writeBytes(bytes)
        check(temp.renameTo(avatar)) { "无法保存同步头像" }
    }
    context.getSharedPreferences("profile", Context.MODE_PRIVATE)
        .edit { putString("nickname", payload.nickname) }
}

/** 当前个人资料（昵称+头像 Base64）。 */
internal suspend fun Store.profilePayload(): ProfilePayload = database { profilePayloadDb() }

/** 保存个人资料：事务表 + 同步变更同事务，保存后立刻触发同步。 */
internal suspend fun Store.setProfile(payload: ProfilePayload) {
    database {
        var newState: ReplicaState? = null
        transaction {
            val sync = SyncTx(this@setProfile, this)
            replaceProfileDb(payload)
            sync.profile()
            newState = sync.finish()
        }
        if (newState != null) lastSyncState = newState
        revision.value += 1
    }
    SyncScheduler.enqueueAfterSave(context)
}

// ---- 多网盘并行：每目标独立同步状态快照 ----
// DB sync_* 表是“当前目标”的状态；切换目标前把整份状态存到
// 该目标目录，换入目标快照并把业务表与快照的差异补成变更
// 入队（其他网盘上发生的新增/修改/删除由此传播到本目标）。
// 锚点/outbox/游标随目标隔离，网盘之间世代不同不再误判回滚。

private fun Store.syncTargetDir(targetId: String): File =
    File(context.filesDir, "sync-targets/" +
        sha256Hex(targetId.toByteArray(Charsets.UTF_8)).take(32))

/** 保存当前 DB 同步状态为该目标快照。未加入空间时无操作。 */
internal suspend fun Store.saveSyncTargetSnapshot(targetId: String) = database {
    val state = lastSyncState ?: loadReplicaState() ?: return@database
    if (state.boundSpaceId == null || !targetId.endsWith(":" + state.boundSpaceId)) return@database
    FileReplicaBackend(syncTargetDir(targetId)).persist(state)
}

/**
 * 换入目标状态：有快照则加载并对账业务差异；无快照且当前
 * 已绑定同一空间则沿用；否则以当前业务数据为基线新建。
 */
internal suspend fun Store.activateSyncTarget(targetId: String, spaceId: String) {
    val snapshot = FileReplicaBackend(syncTargetDir(targetId)).load()
    if (snapshot == null) {
        if (database { syncMeta("space_id") } != spaceId) rebindSyncFresh(spaceId)
        return
    }
    if (snapshot.boundSpaceId != spaceId) throw SyncException.Integrity("本地快照空间不一致")
    database {
        val live = lastSyncState ?: loadReplicaState()
            ?: throw SyncException.Integrity("本地同步状态缺失")
        val updated = reconcileTarget(snapshot, live)
        transaction {
            putSyncMeta("appearance_sync", "1")
            writeReplicaState(updated, null)
        }
        syncJoined = true
        lastSyncState = updated
    }
}

/** 只复制业务变化。各网盘独立维护设备时钟、队列、冲突与索引。 */
internal fun reconcileTarget(snapshot: ReplicaState, live: ReplicaState): ReplicaState {
    val replica = SyncReplica.fromState(snapshot)
    for ((id, record) in live.entities) {
        if (id in live.conflicts || id in snapshot.conflicts) continue
        if (record.isTombstone && id !in snapshot.entities) continue
        recordLocalChange(replica, id, record.kind, record.payload)
    }
    for ((id, record) in snapshot.entities) {
        if (id !in live.entities && id !in snapshot.conflicts && !record.isTombstone &&
            (record.kind == EntityKind.ENTRY || record.kind == EntityKind.STAMP)) {
            recordLocalChange(replica, id, record.kind, null)
        }
    }
    return replica.exportState()
}

internal class TargetReplica(
    val replica: SyncReplica,
    val commit: suspend () -> Unit = {}
)

/**
 * 当前网盘直接使用 SQLite 日志。其他网盘在独立快照上联网，下载的文件
 * 按内容寻址。先保存待上传队列保证重启幂等，再在主库事务成功后推进游标。
 */
internal suspend fun Store.openTargetReplica(target: SyncTarget, primary: Boolean): TargetReplica {
    if (primary) {
        val replica = openSyncReplica()
        if (replica.boundSpaceId() != target.spaceId) throw SyncException.Integrity("本机同步空间不一致")
        return TargetReplica(replica)
    }
    val disk = FileReplicaBackend(syncTargetDir(target.id))
    val baseline = database {
        lastSyncState ?: loadReplicaState()?.also { lastSyncState = it }
            ?: throw SyncException.Integrity("本地同步状态缺失")
    }
    val prior = disk.load() ?: ReplicaState(baseline.deviceId, boundSpaceId = target.spaceId)
    if (prior.boundSpaceId != target.spaceId) throw SyncException.Integrity("本地快照空间不一致")
    val start = reconcileTarget(prior, baseline)
    if (start != prior) disk.persist(start)
    val staged = object : ReplicaBackend by StoreReplicaBackend(this, baseline) {
        override fun persist(state: ReplicaState) = Unit // 本轮结束时原子提交
    }
    val replica = SyncReplica.fromState(start, staged)
    return TargetReplica(replica) {
        val end = replica.exportState()
        val changes = end.entities.values.filter {
            it != start.entities[it.entityId] && it.entityId !in end.conflicts
        }
        if (changes.isNotEmpty()) database {
            val live = lastSyncState ?: throw SyncException.Transient("本地同步状态已更新")
            val merged = SyncReplica.fromState(live)
            for (record in changes) {
                val id = record.entityId
                val current = live.entities[id]
                if (live.boundSpaceId != baseline.boundSpaceId || id in live.conflicts ||
                    (current != baseline.entities[id] && current?.payload != record.payload)) {
                    throw SyncException.Transient("本机有新修改，请重试")
                }
                recordLocalChange(merged, id, record.kind, record.payload)
            }
            val updated = merged.exportState()
            if (updated != live) StoreReplicaBackend(this@openTargetReplica, live).persist(updated)
        }
        if (end != start) disk.persist(end)
    }
}
