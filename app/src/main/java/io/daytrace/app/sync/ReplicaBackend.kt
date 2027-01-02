package io.daytrace.app.sync

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64
import java.util.UUID

/**
 * 同步状态机的全部状态快照（纯数据）。业务接入时 [entities] 的主版本载荷
 * 由业务表重建、落盘时不重复存储；文件后端则整份序列化（测试/演练）。
 */
data class ReplicaState(
    val deviceId: String,
    val entities: Map<String, VersionedRecord> = emptyMap(),
    val conflicts: Map<String, SyncConflict> = emptyMap(),
    val appliedChangeIds: Set<String> = emptySet(),
    val seenChangeIds: Set<String> = emptySet(),
    val outbox: List<SyncChange> = emptyList(),
    val tombstoneAcks: Map<String, Set<String>> = emptyMap(),
    val boundSpaceId: String? = null,
    val indexAnchor: IndexAnchor? = null,
    val appliedDigests: Map<String, String> = emptyMap(),
    val remoteDigests: Map<String, String> = emptyMap(),
    val preparedObjects: Map<String, PreparedObject> = emptyMap(),
    val pendingCommit: PendingCommit? = null,
    val pendingObjectDeletions: Set<String> = emptySet(),
    val collectedTombstones: Map<String, VersionedRecord> = emptyMap(),
    val pullCursorGeneration: Long = 0L,
    val pullCursorSeq: Long = 0L,
    /** 可读命名迁移标记："<spaceId>:<indexGeneration>"，命中时同步不再 list 旧文件。 */
    val readableMigrationMark: String? = null
) {
    init {
        require(deviceId.isNotBlank()) { "deviceId 不得为空" }
    }
}

/**
 * 同步状态持久化后端。状态机每次变更后调用 [persist] 同步落盘；
 * 实现必须保证原子性（要么整份状态提交，要么原状态不变）且失败抛错，
 * 不得静默吞掉。blob 为内容寻址附件本体存储。
 */
interface ReplicaBackend {
    /** 原子持久化整份状态。 */
    fun persist(state: ReplicaState)

    /** 存入附件本体并返回 SHA-256 哈希（重复存入幂等）。 */
    fun putBlob(bytes: ByteArray): String

    /** 本地是否已有该哈希的附件本体。 */
    fun hasBlob(hash: String): Boolean

    /** 取出附件本体，不存在返回 null；哈希校验由状态机统一做。 */
    fun getBlob(hash: String): ByteArray?

    /** 本地全部附件哈希。 */
    fun blobHashes(): Set<String>

    /**
     * 本地是否已有该照片的缩略图预览（0.2.8 仅预览模式）：有预览
     * 即可在列表/日记里看图，原图留在网盘、点开再下载。默认无预览
     * 能力，引擎回退为下载原图，旧后端行为不变。
     */
    fun hasPreview(hash: String): Boolean = false

    /** 存入缩略图预览（小 JPEG，按原图哈希寻址）；重复存入幂等。 */
    fun putPreview(hash: String, bytes: ByteArray) {}

    /** 取出缩略图预览供上传到网盘，不存在返回 null。 */
    fun getPreview(hash: String): ByteArray? = null

    /**
     * 流式打开附件本体（大附件不全量载入内存）。不存在返回 null。
     * 默认实现基于 [getBlob]；文件后端覆写为真流式。调用方负责
     * 关闭返回的流，且须自行校验内容哈希（引擎在加密/上传路径
     * 边读边算）。
     */
    fun openBlobStream(hash: String): InputStream? =
        getBlob(hash)?.inputStream()

    /** 附件本体大小（字节），不存在返回 null。 */
    fun blobSize(hash: String): Long? = getBlob(hash)?.size?.toLong()

    /**
     * 流式存入附件本体并校验哈希：边写临时区边算 SHA-256，
     * 与 [expectedHash] 不符抛 [SyncException.Integrity] 且不留
     * 半成品。默认实现读入内存后走 [putBlob]；文件后端覆写为
     * 真流式（内存占用与附件大小无关）。
     */
    fun putBlobStream(input: InputStream, expectedHash: String): String {
        require(isSha256Hex(expectedHash)) { "blob 哈希非法: $expectedHash" }
        val bytes = input.readBytes()
        if (sha256Hex(bytes) != expectedHash) {
            throw SyncException.Integrity("附件流哈希不符，已丢弃不入本地: $expectedHash")
        }
        return putBlob(bytes)
    }
}

/**
 * 目录文件后端（测试/演练）：全量快照写临时文件、fsync、原子 rename，
 * 末行 SHA-256 校验；加载校验失败抛 [SyncException.Integrity] 且绝不
 * 覆盖原文件。blob 以内容哈希为文件名存放在 directory/blobs/。
 * 快照格式与第五阶段第 1 批完全一致，旧演练目录可直接打开。
 */
class FileReplicaBackend(private val directory: File) : ReplicaBackend {

    /** 加载已存状态；目录无状态文件时返回 null（新建）。 */
    fun load(): ReplicaState? {
        val stateFile = File(directory, STATE_FILE)
        return if (stateFile.isFile) loadSnapshot(stateFile) else null
    }

    override fun persist(state: ReplicaState) {
        directory.mkdirs()
        val lines = mutableListOf(STATE_HEADER, "deviceId=${b64(state.deviceId)}")
        state.entities.values.sortedBy { it.entityId }.forEach {
            lines += "entity=${SyncCodec.encodeInline(SyncCodec.encodeRecord(it))}"
        }
        state.conflicts.values.sortedBy { it.entityId }.forEach { conflict ->
            val parts = mutableListOf(b64(conflict.entityId), b64(conflict.kind.name))
            conflict.versions.forEach {
                parts += SyncCodec.encodeInline(SyncCodec.encodeRecord(it))
            }
            lines += "conflict=" + parts.joinToString(";")
        }
        state.appliedChangeIds.sorted().forEach { lines += "applied=${b64(it)}" }
        state.seenChangeIds.sorted().forEach { lines += "seen=${b64(it)}" }
        state.outbox.forEach {
            lines += "outbox=${SyncCodec.encodeInline(SyncCodec.encodeChange(it))}"
        }
        state.tombstoneAcks.toSortedMap().forEach { (entityId, devices) ->
            devices.sorted().forEach { lines += "ack=${b64(entityId)};${b64(it)}" }
        }
        state.boundSpaceId?.let { lines += "space=${b64(it)}" }
        state.indexAnchor?.let { anchor ->
            lines += "anchor=${anchor.generation};${anchor.headDigest};${anchor.plainDigest}"
            // 非默认值才写：旧快照格式逐字不变，旧演练目录可直接打开。
            if (anchor.keyEpoch > 1L || anchor.checkpointSeq > 0L) {
                lines += "anchorEpoch=${anchor.keyEpoch};${anchor.checkpointSeq};" +
                    (anchor.checkpointDigest ?: "-")
            }
            anchor.entries.toSortedMap().forEach { (changeId, entry) ->
                lines += "anchorEntry=${b64(changeId)};${b64(entry.entityId)};${entry.objectDigest}"
            }
            anchor.collectedEntityIds.sorted().forEach { lines += "anchorCollected=${b64(it)}" }
        }
        state.appliedDigests.toSortedMap().forEach { (changeId, digest) ->
            lines += "appliedDigest=${b64(changeId)};$digest"
        }
        state.remoteDigests.toSortedMap().forEach { (changeId, digest) ->
            lines += "remoteDigest=${b64(changeId)};$digest"
        }
        state.preparedObjects.values.sortedBy { it.key }.forEach {
            lines += "prepared=${b64(it.key)};${it.digest};${it.sizeBytes}"
        }
        state.pendingCommit?.let { commit ->
            lines += "pendingCommit=" + commit.baseGeneration.toString() +
                commit.changeIds.joinToString("") { ";${b64(it)}" }
        }
        state.pendingObjectDeletions.sorted().forEach { lines += "pendingDeletion=${b64(it)}" }
        state.collectedTombstones.values.sortedBy { it.entityId }.forEach {
            lines += "collected=${SyncCodec.encodeInline(SyncCodec.encodeRecord(it))}"
        }
        if (state.pullCursorGeneration > 0L) {
            lines += "pullCursor=${state.pullCursorGeneration};${state.pullCursorSeq}"
        }
        state.readableMigrationMark?.let { lines += "readableMigration=${b64(it)}" }
        val body = lines.joinToString("\n")
        val text = body + "\nsha256=" + sha256Hex(body) + "\n"
        atomicWriteFile(File(directory, STATE_FILE), text.toByteArray(StandardCharsets.UTF_8))
    }

    override fun putBlob(bytes: ByteArray): String {
        val hash = sha256Hex(bytes)
        val target = blobFile(hash)
        if (!target.isFile) {
            target.parentFile?.mkdirs()
            atomicWriteFile(target, bytes)
        }
        return hash
    }

    override fun hasBlob(hash: String): Boolean {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return blobFile(hash).isFile
    }

    override fun getBlob(hash: String): ByteArray? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val file = blobFile(hash)
        if (!file.isFile) return null
        return try {
            file.readBytes()
        } catch (e: IOException) {
            throw SyncException.Transient("读取本地附件失败: $hash", e)
        }
    }

    override fun blobHashes(): Set<String> {
        val dir = File(directory, BLOB_DIR)
        if (!dir.isDirectory) return emptySet()
        return dir.listFiles()
            ?.filter { it.isFile && isSha256Hex(it.name) }
            ?.map { it.name }
            ?.toSortedSet()
            ?: emptySet()
    }

    override fun openBlobStream(hash: String): InputStream? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val file = blobFile(hash)
        if (!file.isFile) return null
        return try {
            FileInputStream(file)
        } catch (e: IOException) {
            throw SyncException.Transient("读取本地附件失败: $hash", e)
        }
    }

    override fun blobSize(hash: String): Long? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val file = blobFile(hash)
        return if (file.isFile) file.length() else null
    }

    override fun putBlobStream(input: InputStream, expectedHash: String): String {
        require(isSha256Hex(expectedHash)) { "blob 哈希非法: $expectedHash" }
        val target = blobFile(expectedHash)
        if (target.isFile) {
            // 已有本体：仍须把流读完并校验，避免把损坏流当成功。
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != expectedHash) {
                throw SyncException.Integrity("附件流哈希不符，已丢弃不入本地: $expectedHash")
            }
            return expectedHash
        }
        val parent = target.parentFile
        parent?.mkdirs()
        val tmp = File(parent, ".tmp-" + UUID.randomUUID().toString())
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            FileOutputStream(tmp).use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    digest.update(buffer, 0, read)
                    out.write(buffer, 0, read)
                }
                out.flush()
                out.channel.force(true)
            }
            if (digest.digest().joinToString("") { "%02x".format(it) } != expectedHash) {
                throw SyncException.Integrity("附件流哈希不符，已丢弃不入本地: $expectedHash")
            }
            try {
                Files.move(
                    tmp.toPath(), target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING
                )
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            return expectedHash
        } catch (e: SyncException) {
            throw e
        } catch (e: IOException) {
            throw SyncException.Transient("暂存附件本体失败: $expectedHash", e)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    override fun hasPreview(hash: String): Boolean {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        return previewFile(hash).isFile
    }

    override fun putPreview(hash: String, bytes: ByteArray) {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val target = previewFile(hash)
        if (!target.isFile) {
            target.parentFile?.mkdirs()
            atomicWriteFile(target, bytes)
        }
    }

    override fun getPreview(hash: String): ByteArray? {
        require(isSha256Hex(hash)) { "blob 哈希非法: $hash" }
        val file = previewFile(hash)
        return if (file.isFile) file.readBytes() else null
    }

    private fun previewFile(hash: String): File =
        File(File(directory, PREVIEW_DIR), "$hash.jpg")

    private fun blobFile(hash: String): File =
        File(File(directory, BLOB_DIR), hash)

    /**
     * 加载并校验快照。任何格式错误或校验不符都抛 [SyncException.Integrity]，
     * 原文件保持原样，绝不用空状态覆盖。
     */
    private fun loadSnapshot(file: File): ReplicaState {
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
        var loadedSpaceId: String? = null
        var loadedAnchorGeneration = 0L
        var loadedAnchorHead: String? = null
        var loadedAnchorPlain: String? = null
        val loadedAnchorEntries = sortedMapOf<String, AnchorEntry>()
        val loadedAnchorCollected = sortedSetOf<String>()
        var loadedAnchorKeyEpoch = 1L
        var loadedAnchorCheckpointSeq = 0L
        var loadedAnchorCheckpointDigest: String? = null
        val loadedAppliedDigests = sortedMapOf<String, String>()
        val loadedRemoteDigests = sortedMapOf<String, String>()
        val loadedPrepared = sortedMapOf<String, PreparedObject>()
        var loadedPendingCommit: PendingCommit? = null
        val loadedPendingDeletions = sortedSetOf<String>()
        val loadedCollected = sortedMapOf<String, VersionedRecord>()
        var loadedPullCursorGeneration = 0L
        var loadedPullCursorSeq = 0L
        var loadedReadableMigrationMark: String? = null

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
                "space" -> loadedSpaceId = unb64(value)
                "anchor" -> {
                    val parts = value.split(";")
                    if (parts.size != 3) throw SyncException.Integrity("锚点字段非法")
                    loadedAnchorGeneration = parts[0].toLong()
                    loadedAnchorHead = parts[1]
                    loadedAnchorPlain = parts[2]
                }
                "anchorEntry" -> {
                    val parts = value.split(";")
                    if (parts.size != 3) throw SyncException.Integrity("锚点条目字段非法")
                    loadedAnchorEntries[unb64(parts[0])] =
                        AnchorEntry(unb64(parts[1]), parts[2])
                }
                "anchorCollected" -> loadedAnchorCollected += unb64(value)
                "anchorEpoch" -> {
                    val parts = value.split(";")
                    if (parts.size != 3) throw SyncException.Integrity("锚点世代字段非法")
                    loadedAnchorKeyEpoch = parts[0].toLong()
                    loadedAnchorCheckpointSeq = parts[1].toLong()
                    loadedAnchorCheckpointDigest = parts[2].takeIf { it != "-" }
                }
                "appliedDigest" -> {
                    val parts = value.split(";")
                    if (parts.size != 2) throw SyncException.Integrity("变更摘要字段非法")
                    loadedAppliedDigests[unb64(parts[0])] = parts[1]
                }
                "remoteDigest" -> {
                    val parts = value.split(";")
                    if (parts.size != 2) throw SyncException.Integrity("远端摘要字段非法")
                    loadedRemoteDigests[unb64(parts[0])] = parts[1]
                }
                "prepared" -> {
                    val parts = value.split(";")
                    if (parts.size != 3) throw SyncException.Integrity("准备日志字段非法")
                    val prepared = PreparedObject(
                        unb64(parts[0]), parts[1], parts[2].toLong()
                    )
                    loadedPrepared[prepared.key] = prepared
                }
                "pendingCommit" -> {
                    val parts = value.split(";")
                    if (parts.size < 2) throw SyncException.Integrity("提交日志字段非法")
                    loadedPendingCommit = PendingCommit(
                        changeIds = parts.drop(1).map { unb64(it) },
                        baseGeneration = parts[0].toLong()
                    )
                }
                "pendingDeletion" -> loadedPendingDeletions += unb64(value)
                "collected" -> {
                    val record = SyncCodec.decodeRecord(SyncCodec.decodeInline(value))
                    if (!record.isTombstone) {
                        throw SyncException.Integrity("墓碑注册记录不是墓碑")
                    }
                    loadedCollected[record.entityId] = record
                }
                "pullCursor" -> {
                    val parts = value.split(";")
                    if (parts.size != 2) throw SyncException.Integrity("拉取游标字段非法")
                    loadedPullCursorGeneration = parts[0].toLong()
                    loadedPullCursorSeq = parts[1].toLong()
                }
                "readableMigration" -> loadedReadableMigrationMark = unb64(value)
                else -> throw SyncException.Integrity("本地同步状态含未知字段: $key")
            }
        }
        val id = loadedDeviceId
            ?: throw SyncException.Integrity("本地同步状态缺少 deviceId，拒绝加载")
        val loadedAnchor = if (loadedAnchorHead != null && loadedAnchorPlain != null) {
            IndexAnchor(
                generation = loadedAnchorGeneration,
                headDigest = loadedAnchorHead,
                plainDigest = loadedAnchorPlain,
                entries = loadedAnchorEntries,
                collectedEntityIds = loadedAnchorCollected,
                keyEpoch = loadedAnchorKeyEpoch,
                checkpointSeq = loadedAnchorCheckpointSeq,
                checkpointDigest = loadedAnchorCheckpointDigest
            )
        } else {
            null
        }
        return ReplicaState(
            deviceId = id,
            entities = loadedEntities,
            conflicts = loadedConflicts,
            appliedChangeIds = loadedApplied,
            seenChangeIds = loadedSeen,
            outbox = loadedOutbox,
            tombstoneAcks = loadedAcks.mapValues { it.value.toSet() },
            boundSpaceId = loadedSpaceId,
            indexAnchor = loadedAnchor,
            appliedDigests = loadedAppliedDigests,
            remoteDigests = loadedRemoteDigests,
            preparedObjects = loadedPrepared,
            pendingCommit = loadedPendingCommit,
            pendingObjectDeletions = loadedPendingDeletions,
            collectedTombstones = loadedCollected,
            pullCursorGeneration = loadedPullCursorGeneration,
            pullCursorSeq = loadedPullCursorSeq,
            readableMigrationMark = loadedReadableMigrationMark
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

    private companion object {
        const val STATE_FILE = "sync-state.txt"
        const val STATE_HEADER = "DT-SYNC-STATE 1"
        const val BLOB_DIR = "blobs"
        const val PREVIEW_DIR = "previews"
    }
}
