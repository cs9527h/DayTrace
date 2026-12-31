package io.daytrace.app.sync

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.UUID

/** 远端变更应用到本地副本的结果。 */
enum class ApplyOutcome {
    /** 变更支配本地版本（或实体首次出现），已替换为新版本。 */
    APPLIED,

    /** 同一 changeId 已应用过，重复到达无副作用（幂等）。 */
    DUPLICATE,

    /** 变更被本地版本支配（因果上已包含），跳过。 */
    STALE,

    /** 与本地版本并发，已保留全部版本进入冲突，等待用户解决。 */
    CONFLICT
}

/**
 * 本地同步副本：一台设备眼中的全部同步状态。
 *
 * 持有实体当前版本、冲突（双版本保留）、已应用/已见变更集合（拉取游标）、
 * 离线发件箱 outbox、墓碑确认记录与附件 blob 本地存储。
 *
 * 持久化（directory 非空时）：全量快照写临时文件、fsync、原子 rename 覆盖，
 * 快照末行带 SHA-256 校验行；加载时校验失败抛 [SyncException.Integrity]
 * 且绝不覆盖原文件——损坏时拒绝加载而不是用空库顶替。blob 以内容哈希为
 * 文件名存放在 directory/blobs/ 下，单独原子写入。
 *
 * 全部公开方法线程安全（内部串行）。directory 为 null 时为纯内存副本，
 * 供测试与演练使用，进程结束即消失。
 *
 * @param directory 副本持久化目录，null 表示纯内存。
 * @param deviceId 指定设备 ID；持久化副本已存在时必须与已存 ID 一致，
 *   为 null 时沿用已存 ID，新建时随机生成并持久化。设备 ID 只区分变更来源
 *   与墓碑确认，不采集任何硬件指纹。
 */
class SyncReplica(
    private val directory: File? = null,
    deviceId: String? = null
) {

    /** 本设备 ID，首次创建时生成并持久化，之后恒定。 */
    val deviceId: String

    private val entities = sortedMapOf<String, VersionedRecord>()
    private val conflictMap = sortedMapOf<String, SyncConflict>()
    private val appliedChangeIds = sortedSetOf<String>()
    private val seenChangeIds = sortedSetOf<String>()
    private val outboxChanges = mutableListOf<SyncChange>()
    private val tombstoneAcks = sortedMapOf<String, MutableSet<String>>()
    private val memoryBlobs = sortedMapOf<String, ByteArray>()

    init {
        val stateFile = directory?.let { File(it, STATE_FILE) }
        if (stateFile != null && stateFile.isFile) {
            val loaded = loadSnapshot(stateFile)
            if (deviceId != null && deviceId != loaded.deviceId) {
                throw IllegalArgumentException(
                    "deviceId 与已持久化副本不一致，重置设备身份须新建副本目录"
                )
            }
            this.deviceId = loaded.deviceId
            entities.putAll(loaded.entities)
            conflictMap.putAll(loaded.conflicts)
            appliedChangeIds.addAll(loaded.applied)
            seenChangeIds.addAll(loaded.seen)
            outboxChanges.addAll(loaded.outbox)
            loaded.acks.forEach { (entityId, devices) ->
                tombstoneAcks[entityId] = devices.toSortedSet()
            }
        } else {
            require(deviceId == null || deviceId.isNotBlank()) { "deviceId 不得为空" }
            this.deviceId = deviceId ?: UUID.randomUUID().toString()
            if (directory != null) {
                directory.mkdirs()
                persist()
            }
        }
    }

    // ---- 本地变更 ----

    /**
     * 本地新建或修改实体：以当前版本（及冲突全部分支）向量为父版本生成新变更，
     * 立即应用到本地并入 outbox 待推送。离线时只进队列，不阻塞编辑。
     * 对冲突中实体调用等价于以新载荷解决冲突（新向量覆盖全部分支）。
     *
     * @return 已入队的变更。
     */
    @Synchronized
    fun localUpsert(
        entityId: String,
        kind: EntityKind,
        payload: SyncPayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange {
        require(payload.kind == kind) { "载荷种类与实体种类不一致" }
        return localChange(entityId, kind, payload, wallTimeEpochMilli)
    }

    /**
     * 本地永久删除实体：生成墓碑变更并入 outbox。
     * 进回收站不是删除，应走 [localUpsert] 写 trashed=true 的条目载荷。
     */
    @Synchronized
    fun localDelete(
        entityId: String,
        kind: EntityKind,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange = localChange(entityId, kind, null, wallTimeEpochMilli)

    /** [localUpsert] 的条目便捷版。 */
    @Synchronized
    fun upsertEntry(
        entityId: String,
        payload: EntryPayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange = localUpsert(entityId, EntityKind.ENTRY, payload, wallTimeEpochMilli)

    /** [localUpsert] 的邮票便捷版，entityId 约定为日期 ISO 字符串。 */
    @Synchronized
    fun upsertStamp(
        payload: StampPayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange = localUpsert(payload.dateIso, EntityKind.STAMP, payload, wallTimeEpochMilli)

    /** [localUpsert] 的外观便捷版，entityId 约定为 [APPEARANCE_ENTITY_ID]。 */
    @Synchronized
    fun upsertAppearance(
        payload: AppearancePayload,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange =
        localUpsert(APPEARANCE_ENTITY_ID, EntityKind.APPEARANCE, payload, wallTimeEpochMilli)

    private fun localChange(
        entityId: String,
        kind: EntityKind,
        payload: SyncPayload?,
        wallTimeEpochMilli: Long
    ): SyncChange {
        val existing = entities[entityId]
        require(existing == null || existing.kind == kind) { "实体种类不可变更: $entityId" }
        var base = existing?.vector ?: VersionVector.EMPTY
        conflictMap[entityId]?.versions?.forEach { base = base.merge(it.vector) }
        val change = SyncChange(
            changeId = UUID.randomUUID().toString(),
            entityId = entityId,
            kind = kind,
            deviceId = deviceId,
            vector = base.increment(deviceId),
            payload = payload,
            wallTimeEpochMilli = wallTimeEpochMilli
        )
        entities[entityId] = VersionedRecord.fromChange(change)
        conflictMap.remove(entityId)
        // 新墓碑的确认从本机重新起算；复活（非墓碑）则清除旧确认记录。
        if (payload == null) {
            tombstoneAcks[entityId] = sortedSetOf(deviceId)
        } else {
            tombstoneAcks.remove(entityId)
        }
        appliedChangeIds += change.changeId
        seenChangeIds += change.changeId
        outboxChanges += change
        persist()
        return change
    }

    // ---- 远端变更应用 ----

    /**
     * 应用一条远端变更，只按版本向量判定因果，墙钟不参与：
     * - 重复 changeId 直接返回 [ApplyOutcome.DUPLICATE]，无副作用；
     * - 支配本地（及冲突全部分支）则替换并清除冲突；
     * - 被本地任一版本支配则跳过（[ApplyOutcome.STALE]）；
     * - 并发则保留全部版本进入冲突。删除与并发编辑相遇时保留修改、
     *   暂停删除：主版本呈现非墓碑一方，墓碑版本仍保留在冲突中待用户确认。
     *
     * 协议版本高于本机支持时抛 [SyncException.Permanent] 且不标记已见，
     * 调用方须暂停拉取并提示升级，不得跳过该变更继续应用后续变更。
     */
    @Synchronized
    fun applyRemote(change: SyncChange): ApplyOutcome {
        if (change.protocolVersion > SyncChange.CURRENT_PROTOCOL_VERSION) {
            throw SyncException.Permanent(
                "远端变更协议版本 ${change.protocolVersion} 高于本机支持的 " +
                    "${SyncChange.CURRENT_PROTOCOL_VERSION}，暂停拉取并提示升级"
            )
        }
        if (change.changeId in appliedChangeIds) {
            seenChangeIds += change.changeId
            persist()
            return ApplyOutcome.DUPLICATE
        }
        val existing = entities[change.entityId]
        require(existing == null || existing.kind == change.kind) {
            "远端变更实体种类与本地不一致: ${change.entityId}"
        }
        val incoming = VersionedRecord.fromChange(change)
        val conflict = conflictMap[change.entityId]
        val versions = conflict?.versions ?: listOfNotNull(existing)

        val outcome: ApplyOutcome
        when {
            versions.isEmpty() -> {
                entities[change.entityId] = incoming
                if (incoming.isTombstone) {
                    tombstoneAcks.getOrPut(change.entityId) { sortedSetOf() } += deviceId
                }
                outcome = ApplyOutcome.APPLIED
            }
            versions.any { it.vector == incoming.vector && it.payload == incoming.payload } -> {
                // 同一因果版本已在本地（含冲突分支中），内容一致，无需保留副本。
                outcome = ApplyOutcome.STALE
            }
            versions.all { incoming.vector.dominates(it.vector) } -> {
                entities[change.entityId] = incoming
                conflictMap.remove(change.entityId)
                if (incoming.isTombstone) {
                    tombstoneAcks.getOrPut(change.entityId) { sortedSetOf() } += deviceId
                } else {
                    tombstoneAcks.remove(change.entityId)
                }
                outcome = ApplyOutcome.APPLIED
            }
            versions.any { it.vector.dominates(incoming.vector) } -> {
                outcome = ApplyOutcome.STALE
            }
            else -> {
                // 并发（含同向量异内容、删除 vs 编辑）：保留全部版本。
                val updated = if (conflict == null) {
                    SyncConflict(
                        entityId = change.entityId,
                        kind = change.kind,
                        local = versions.single(),
                        remote = incoming
                    )
                } else {
                    conflict.copy(extraVersions = conflict.extraVersions + incoming)
                }
                conflictMap[change.entityId] = updated
                entities[change.entityId] = pickPrimary(existing, updated.versions)
                outcome = ApplyOutcome.CONFLICT
            }
        }
        appliedChangeIds += change.changeId
        seenChangeIds += change.changeId
        persist()
        return outcome
    }

    /**
     * 主版本选择：删除与并发编辑相遇时呈现修改一方（暂停删除）；
     * 其余情况保持原主版本，不按时间戳选胜者。
     */
    private fun pickPrimary(
        current: VersionedRecord?,
        versions: List<VersionedRecord>
    ): VersionedRecord {
        if (current != null && !current.isTombstone) return current
        return versions.firstOrNull { !it.isTombstone } ?: versions.first()
    }

    /**
     * 解决冲突：以用户选定/合并后的载荷生成新变更，新向量覆盖冲突全部分支，
     * 同步到其他设备后各方收敛。[payload] 为 null 表示确认删除（墓碑）。
     * 新变更同时应用到本地并入 outbox。
     */
    @Synchronized
    fun resolveConflict(
        entityId: String,
        payload: SyncPayload?,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange {
        val conflict = conflictMap[entityId]
            ?: throw IllegalStateException("实体无待解决冲突: $entityId")
        require(payload == null || payload.kind == conflict.kind) { "载荷种类与实体种类不一致" }
        return localChange(entityId, conflict.kind, payload, wallTimeEpochMilli)
    }

    /** 以冲突中某个已有版本的载荷解决冲突（用户选择保留其一）。 */
    @Synchronized
    fun resolveConflictWith(
        entityId: String,
        chosen: VersionedRecord,
        wallTimeEpochMilli: Long = System.currentTimeMillis()
    ): SyncChange {
        require(chosen.entityId == entityId) { "所选版本不属于该实体" }
        return resolveConflict(entityId, chosen.payload, wallTimeEpochMilli)
    }

    // ---- 查询 ----

    /** 某实体的当前主版本，不存在返回 null。冲突中返回呈现用主版本，全部版本见 [conflict]。 */
    @Synchronized
    fun record(entityId: String): VersionedRecord? = entities[entityId]

    /** 全部实体主版本（含墓碑），按键排序。 */
    @Synchronized
    fun records(): List<VersionedRecord> = entities.values.toList()

    /** 全部存活实体主版本（不含墓碑）。 */
    @Synchronized
    fun liveRecords(): List<VersionedRecord> = entities.values.filter { !it.isTombstone }

    /** 某实体的冲突，不存在返回 null。 */
    @Synchronized
    fun conflict(entityId: String): SyncConflict? = conflictMap[entityId]

    /** 全部待解决冲突。 */
    @Synchronized
    fun conflicts(): List<SyncConflict> = conflictMap.values.toList()

    /** 是否存在待解决冲突。 */
    @Synchronized
    fun hasConflicts(): Boolean = conflictMap.isNotEmpty()

    /** outbox 中待推送变更（入队顺序）。失败保留、重试重放同一批变更。 */
    @Synchronized
    fun pendingChanges(): List<SyncChange> = outboxChanges.toList()

    /** 已应用变更 ID 集合（去重依据）。 */
    @Synchronized
    fun appliedChangeIds(): Set<String> = appliedChangeIds.toSet()

    /** 拉取游标：已见远端变更 ID 集合，持久化后重启不重复拉取。 */
    @Synchronized
    fun seenChangeIds(): Set<String> = seenChangeIds.toSet()

    /** 某变更是否已见（拉取时跳过依据）。 */
    @Synchronized
    fun isSeen(changeId: String): Boolean = changeId in seenChangeIds

    /** 从全部版本向量与确认记录推导的已知设备集合（含本机）。 */
    @Synchronized
    fun knownDeviceIds(): Set<String> {
        val devices = sortedSetOf(deviceId)
        entities.values.forEach { devices += it.vector.entries.keys }
        conflictMap.values.forEach { conflict ->
            conflict.versions.forEach { devices += it.vector.entries.keys }
        }
        tombstoneAcks.values.forEach { devices += it }
        return devices
    }

    // ---- 引擎回调 ----

    /** 标记变更已成功推送（或远端已存在），从 outbox 移除并持久化。 */
    @Synchronized
    fun markPushed(changeIds: Collection<String>) {
        if (changeIds.isEmpty()) return
        val done = changeIds.toSet()
        if (outboxChanges.removeAll { it.changeId in done }) persist()
    }

    /** 标记远端变更已见（推进拉取游标）并持久化。 */
    @Synchronized
    fun markSeen(changeIds: Collection<String>) {
        if (seenChangeIds.addAll(changeIds)) persist()
    }

    // ---- 墓碑回收 ----

    /** 记录某设备已确认应用某实体的墓碑。 */
    @Synchronized
    fun markTombstoneAcknowledged(entityId: String, ackDeviceId: String) {
        require(ackDeviceId.isNotBlank()) { "ackDeviceId 不得为空" }
        val acks = tombstoneAcks.getOrPut(entityId) { sortedSetOf() }
        if (acks.add(ackDeviceId)) persist()
    }

    /** 某实体墓碑已被哪些设备确认。 */
    @Synchronized
    fun tombstoneAcknowledgedBy(entityId: String): Set<String> =
        tombstoneAcks[entityId]?.toSet() ?: emptySet()

    /**
     * 墓碑是否可回收：同时满足「全部已知设备都确认应用过墓碑」与
     * 「最短保留期已过」才为 true。长期离线设备未确认时不得回收；
     * 实体处于冲突中或不是墓碑时恒为 false。[knownDeviceIds] 为空时
     * 无法确认全员已达，返回 false。保留期自墓碑墙钟时间起算，
     * 时钟偏快只会推迟回收，不会提前。
     */
    @Synchronized
    fun canCollectTombstone(
        entityId: String,
        knownDeviceIds: Set<String>,
        nowEpochMilli: Long = System.currentTimeMillis(),
        retentionMillis: Long = DEFAULT_TOMBSTONE_RETENTION_MILLIS
    ): Boolean {
        val record = entities[entityId] ?: return false
        if (!record.isTombstone || conflictMap.containsKey(entityId)) return false
        if (knownDeviceIds.isEmpty()) return false
        val acks = tombstoneAcks[entityId] ?: emptySet()
        if (!acks.containsAll(knownDeviceIds)) return false
        return nowEpochMilli - record.wallTimeEpochMilli >= retentionMillis
    }

    /**
     * 回收全部满足 [canCollectTombstone] 的墓碑，返回被回收的实体 ID。
     * 已应用/已见集合保留，旧变更重拉仍判重复，不会让已删记录复活。
     */
    @Synchronized
    fun collectTombstones(
        knownDeviceIds: Set<String>,
        nowEpochMilli: Long = System.currentTimeMillis(),
        retentionMillis: Long = DEFAULT_TOMBSTONE_RETENTION_MILLIS
    ): List<String> {
        val collectable = entities.keys.filter {
            canCollectTombstone(it, knownDeviceIds, nowEpochMilli, retentionMillis)
        }
        if (collectable.isEmpty()) return emptyList()
        collectable.forEach {
            entities.remove(it)
            tombstoneAcks.remove(it)
        }
        persist()
        return collectable
    }

    // ---- 附件 blob 本地存储 ----

    /**
     * 存入附件本体，返回其 SHA-256 哈希（内容寻址，重复存入幂等）。
     * 条目载荷引用哈希，引擎推送时先传 blob 再传变更。
     */
    @Synchronized
    fun putBlob(bytes: ByteArray): String {
        val hash = sha256Hex(bytes)
        if (directory == null) {
            if (!memoryBlobs.containsKey(hash)) memoryBlobs[hash] = bytes.copyOf()
        } else {
            val target = blobFile(hash)
            if (!target.isFile) {
                target.parentFile?.mkdirs()
                atomicWriteFile(target, bytes)
            }
        }
        return hash
    }

    /** 本地是否已有该哈希的附件本体。 */
    @Synchronized
    fun hasBlob(hash: String): Boolean {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return if (directory == null) memoryBlobs.containsKey(hash) else blobFile(hash).isFile
    }

    /**
     * 取出附件本体，不存在返回 null。取出时校验哈希，
     * 本地副本损坏抛 [SyncException.Integrity]，不得把损坏字节当完好原图用。
     */
    @Synchronized
    fun getBlob(hash: String): ByteArray? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val bytes = if (directory == null) {
            memoryBlobs[hash]?.copyOf() ?: return null
        } else {
            val file = blobFile(hash)
            if (!file.isFile) return null
            try {
                file.readBytes()
            } catch (e: IOException) {
                throw SyncException.Transient("读取本地附件失败: $hash", e)
            }
        }
        if (sha256Hex(bytes) != hash) {
            throw SyncException.Integrity("本地附件哈希不符，已损坏: $hash")
        }
        return bytes
    }

    /** 本地全部附件哈希。 */
    @Synchronized
    fun blobHashes(): Set<String> {
        if (directory == null) return memoryBlobs.keys.toSet()
        val dir = File(directory, BLOB_DIR)
        if (!dir.isDirectory) return emptySet()
        return dir.listFiles()
            ?.filter { it.isFile && isSha256Hex(it.name) }
            ?.map { it.name }
            ?.toSortedSet()
            ?: emptySet()
    }

    private fun blobFile(hash: String): File =
        File(File(requireNotNull(directory), BLOB_DIR), hash)

    // ---- 持久化 ----

    private class LoadedState(
        val deviceId: String,
        val entities: Map<String, VersionedRecord>,
        val conflicts: Map<String, SyncConflict>,
        val applied: Set<String>,
        val seen: Set<String>,
        val outbox: List<SyncChange>,
        val acks: Map<String, Set<String>>
    )

    /** 全量快照原子持久化；纯内存副本为无操作。调用方须已持有本对象锁（init 除外）。 */
    private fun persist() {
        val dir = directory ?: return
        dir.mkdirs()
        val lines = mutableListOf(STATE_HEADER, "deviceId=${b64(deviceId)}")
        entities.values.forEach {
            lines += "entity=${SyncCodec.encodeInline(SyncCodec.encodeRecord(it))}"
        }
        conflictMap.values.forEach { conflict ->
            val parts = mutableListOf(b64(conflict.entityId), b64(conflict.kind.name))
            conflict.versions.forEach {
                parts += SyncCodec.encodeInline(SyncCodec.encodeRecord(it))
            }
            lines += "conflict=" + parts.joinToString(";")
        }
        appliedChangeIds.forEach { lines += "applied=${b64(it)}" }
        seenChangeIds.forEach { lines += "seen=${b64(it)}" }
        outboxChanges.forEach {
            lines += "outbox=${SyncCodec.encodeInline(SyncCodec.encodeChange(it))}"
        }
        tombstoneAcks.forEach { (entityId, devices) ->
            devices.forEach { lines += "ack=${b64(entityId)};${b64(it)}" }
        }
        val body = lines.joinToString("\n")
        val text = body + "\nsha256=" + sha256Hex(body) + "\n"
        atomicWriteFile(File(dir, STATE_FILE), text.toByteArray(StandardCharsets.UTF_8))
    }

    /**
     * 加载并校验快照。任何格式错误或校验不符都抛 [SyncException.Integrity]，
     * 原文件保持原样，绝不用空状态覆盖。
     */
    private fun loadSnapshot(file: File): LoadedState {
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (e: IOException) {
            throw SyncException.Integrity("本地同步状态不可读，拒绝加载: ${file.name}", e)
        }
        val lines = text.trimEnd('\n', '\r').split("\n")
        if (lines.size < 3 || lines.first() != STATE_HEADER) {
            throw SyncException.Integrity("本地同步状态头非法，拒绝加载且不覆盖原文件")
        }
        val checksumLine = lines.last()
        if (!checksumLine.startsWith("sha256=")) {
            throw SyncException.Integrity("本地同步状态缺少校验行，拒绝加载且不覆盖原文件")
        }
        val body = lines.dropLast(1).joinToString("\n")
        if (sha256Hex(body) != checksumLine.removePrefix("sha256=")) {
            throw SyncException.Integrity("本地同步状态校验和不符，已损坏，拒绝加载且不覆盖原文件")
        }

        var loadedDeviceId: String? = null
        val loadedEntities = sortedMapOf<String, VersionedRecord>()
        val loadedConflicts = sortedMapOf<String, SyncConflict>()
        val loadedApplied = sortedSetOf<String>()
        val loadedSeen = sortedSetOf<String>()
        val loadedOutbox = mutableListOf<SyncChange>()
        val loadedAcks = sortedMapOf<String, MutableSet<String>>()

        for (line in lines.subList(1, lines.size - 1)) {
            val sep = line.indexOf('=')
            if (sep <= 0) throw SyncException.Integrity("本地同步状态字段行非法")
            val key = line.substring(0, sep)
            val value = line.substring(sep + 1)
            when (key) {
                "deviceId" -> loadedDeviceId = unb64(value)
                "entity" -> {
                    val record = SyncCodec.decodeRecord(SyncCodec.decodeInline(value))
                    loadedEntities[record.entityId] = record
                }
                "conflict" -> {
                    val parts = value.split(";")
                    if (parts.size < 4) throw SyncException.Integrity("冲突记录字段不足")
                    val versions = parts.drop(2).map {
                        SyncCodec.decodeRecord(SyncCodec.decodeInline(it))
                    }
                    val conflict = SyncConflict(
                        entityId = unb64(parts[0]),
                        kind = EntityKind.valueOf(unb64(parts[1])),
                        local = versions[0],
                        remote = versions[1],
                        extraVersions = versions.drop(2)
                    )
                    loadedConflicts[conflict.entityId] = conflict
                }
                "applied" -> loadedApplied += unb64(value)
                "seen" -> loadedSeen += unb64(value)
                "outbox" -> loadedOutbox += SyncCodec.decodeChange(SyncCodec.decodeInline(value))
                "ack" -> {
                    val parts = value.split(";")
                    if (parts.size != 2) throw SyncException.Integrity("墓碑确认字段非法")
                    loadedAcks.getOrPut(unb64(parts[0])) { sortedSetOf() } += unb64(parts[1])
                }
                else -> throw SyncException.Integrity("本地同步状态含未知字段: $key")
            }
        }
        val id = loadedDeviceId
            ?: throw SyncException.Integrity("本地同步状态缺少 deviceId，拒绝加载")
        return LoadedState(
            id, loadedEntities, loadedConflicts, loadedApplied, loadedSeen, loadedOutbox, loadedAcks
        )
    }

    /** 临时文件 + fsync + 原子 rename 写文件。 */
    private fun atomicWriteFile(target: File, bytes: ByteArray) {
        val parent = target.parentFile
            ?: throw SyncException.Permanent("目标路径无父目录: ${target.path}")
        if (!parent.exists()) parent.mkdirs()
        val tmp = File(parent, ".tmp-" + UUID.randomUUID().toString())
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.flush()
                out.channel.force(true)
            }
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            try {
                java.io.RandomAccessFile(parent, "r").use { it.channel.force(true) }
            } catch (_: Exception) {
                // 目录 fsync 尽力而为，部分文件系统不支持。
            }
        } catch (e: IOException) {
            throw SyncException.Transient("持久化同步状态失败: ${target.name}", e)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun b64(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun unb64(value: String): String = try {
        String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        throw SyncException.Integrity("本地同步状态 Base64 字段非法", e)
    }

    companion object {
        /** 外观实体的固定 entityId。 */
        const val APPEARANCE_ENTITY_ID: String = "appearance"

        /** 墓碑默认最短保留期：90 天。 */
        const val DEFAULT_TOMBSTONE_RETENTION_MILLIS: Long = 90L * 24 * 60 * 60 * 1000

        private const val STATE_FILE = "sync-state.txt"
        private const val STATE_HEADER = "DT-SYNC-STATE 1"
        private const val BLOB_DIR = "blobs"

        /** 纯内存副本（测试/演练），不落盘。 */
        fun inMemory(deviceId: String = UUID.randomUUID().toString()): SyncReplica =
            SyncReplica(directory = null, deviceId = deviceId)

        /** 打开（或新建）目录持久化副本。 */
        fun open(directory: File, deviceId: String? = null): SyncReplica =
            SyncReplica(directory = directory, deviceId = deviceId)
    }
}
