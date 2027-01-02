package io.daytrace.app.sync

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * 同步空间元数据、增量索引与设备确认的远端对象模型（纯 Kotlin/JVM）。
 *
 * 远端布局（键名不含正文、标签、日期）：
 * - `meta/space.sync`：空间身份、协议版本、加密配置标识。未加密，
 *   是任何写入前的门禁依据；不含明文哈希与内容信息。
 * - `index/head.sync`：增量索引头，条件写（CAS）推进。加密模式下
 *   整体加密（AAD 绑定键名），未加密模式下为带校验和的确定性文本。
 * - `changes/<changeId>.sync`：不可变变更对象，只有被索引引用才算提交；
 *   未被索引引用的对象是未完成提交的孤儿，拉取方忽略、推送方重试复用。
 * - `blobs/<objectId>`：附件本体。加密模式 objectId 为 HMAC 密钥化标识，
 *   未加密模式为明文哈希（渠道本就能读内容）。
 * - `devices/<deviceId>.sync`：设备已确认的索引世代，供墓碑回收判定。
 *
 * 索引语义：
 * - [SyncIndex.generation] 单调递增，[SyncIndex.parentDigest] 指向上一代
 *   索引明文摘要，形成摘要链；推进只能靠 putConditional CAS，竞争失败
 *   读回合并后重试，绝不覆盖他人已提交的条目。
 * - 条目只增不改：同一 changeId 的对象摘要永不变更；唯一允许的条目
 *   移除是墓碑远端回收，且必须同时在 [SyncIndex.collectedTombstones]
 *   留下删除注册记录，防止旧记录复活。
 * - 本地防回滚锚点（SyncReplica 中的 IndexAnchor）记录已见最高世代与
 *   条目摘要集合；远端世代倒退、同世代异摘要、条目无故消失一律按
 *   完整性失败暂停，不跟随回滚。新设备无锚点时只能做首次信任
 *   （trust-on-first-use）：校验空间/协议/加密配置与索引自洽性后
 *   建立锚点，无法识别「加入前已被整体回滚」的远端，这是明确边界。
 */

/** 同步空间元数据（meta/space.sync，未加密）。 */
data class SpaceMeta(
    val spaceId: String,
    val protocolVersion: Int,
    /** 加密配置标识：`none-v1` 或 `aes256gcm-v1:<空间指纹>`。 */
    val encryptionConfig: String,
    val createdWallTimeEpochMilli: Long
) {
    init {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        require(protocolVersion >= 1) { "protocolVersion 必须为正数" }
        require(encryptionConfig.isNotBlank()) { "encryptionConfig 不得为空" }
    }
}

/** 索引中对一个附件对象的引用：只含对象标识与密文/本体摘要校验信息。 */
data class BlobRef(
    /** 附件对象标识（键为 blobs/<objectId>）；加密模式为 HMAC 标识。 */
    val objectId: String,
    /** 远端对象字节的 SHA-256（加密模式即密文摘要），只作完整性校验。 */
    val objectDigest: String,
    val sizeBytes: Long
) {
    init {
        require(objectId.isNotBlank() && '/' !in objectId) { "objectId 非法" }
        require(isSha256Hex(objectDigest)) { "objectDigest 必须是 SHA-256 十六进制" }
        require(sizeBytes >= 0) { "sizeBytes 不得为负" }
    }
}

/** 索引中的一条已提交变更引用。 */
data class IndexEntry(
    /** 全局单调序号，拉取分页游标以它为序。 */
    val seq: Long,
    /** 本条目被提交进索引的世代（墓碑回收的设备确认判定用）。 */
    val addedGeneration: Long,
    val changeId: String,
    val entityId: String,
    val kind: EntityKind,
    val tombstone: Boolean,
    /** 变更对象字节的 SHA-256（加密模式即密文摘要）。 */
    val objectDigest: String,
    val sizeBytes: Long,
    val blobs: List<BlobRef> = emptyList()
) {
    init {
        require(seq >= 1) { "seq 必须为正数" }
        require(addedGeneration >= 1) { "addedGeneration 必须为正数" }
        require(changeId.isNotBlank()) { "changeId 不得为空" }
        require(entityId.isNotBlank()) { "entityId 不得为空" }
        require(isSha256Hex(objectDigest)) { "objectDigest 必须是 SHA-256 十六进制" }
        require(sizeBytes >= 0) { "sizeBytes 不得为负" }
    }
}

/**
 * 增量索引头。条目按 [IndexEntry.seq] 排序；[plainDigest] 是索引明文
 * （加密前确定性文本）的 SHA-256，供摘要链与本地锚点比对。
 */
data class SyncIndex(
    val spaceId: String,
    val protocolVersion: Int,
    val generation: Long,
    /** 上一代索引明文摘要；创世索引为 "-"。 */
    val parentDigest: String,
    val nextSeq: Long,
    val entries: List<IndexEntry> = emptyList(),
    /** 已远端回收的墓碑注册记录（删除事实的持久证明）。 */
    val collectedTombstones: List<VersionedRecord> = emptyList(),
    /**
     * 写入本代索引的数据密钥世代（轮换后递增，见 SyncKeyLifecycle）。
     * 世代推进是重加密后条目对象摘要合法变化的唯一依据：锚点校验
     * 只在索引世代高于锚点世代时容忍摘要变化，条目消失仍只允许
     * 墓碑回收。旧索引无此字段，解码默认 1。
     */
    val keyEpoch: Long = 1L,
    /**
     * 检查点压缩：seq 不大于此值的条目已移入检查点对象
     * `index/checkpoint-<checkpointSeq>.sync`，本头只保留其后条目。
     * 0 表示未压缩。检查点对象明文摘要记在 [checkpointDigest]，
     * 由本头（及本地锚点）锚定，防回滚/篡改。
     */
    val checkpointSeq: Long = 0L,
    /** 检查点对象明文摘要；未压缩时为 null。 */
    val checkpointDigest: String? = null,
    /** 检查点内条目数（诊断与完整性核对）。 */
    val checkpointEntryCount: Int = 0
) {
    init {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        require(protocolVersion >= 1) { "protocolVersion 必须为正数" }
        require(generation >= 1) { "generation 必须为正数" }
        require(parentDigest == "-" || isSha256Hex(parentDigest)) { "parentDigest 非法" }
        require(nextSeq >= 1) { "nextSeq 必须为正数" }
        require(keyEpoch >= 1) { "keyEpoch 必须为正数" }
        require(checkpointSeq >= 0) { "checkpointSeq 不得为负" }
        require(checkpointEntryCount >= 0) { "checkpointEntryCount 不得为负" }
        require(
            (checkpointSeq == 0L && checkpointDigest == null && checkpointEntryCount == 0) ||
                (checkpointSeq > 0 && checkpointDigest != null &&
                    isSha256Hex(checkpointDigest) && checkpointEntryCount > 0)
        ) { "检查点字段不一致" }
        require(entries.all { it.seq > checkpointSeq }) {
            "索引头不得保留已进入检查点的条目"
        }
        require(entries.map { it.changeId }.distinct().size == entries.size) {
            "索引条目 changeId 不得重复"
        }
        require(entries.map { it.seq }.distinct().size == entries.size) {
            "索引条目 seq 不得重复"
        }
        require(collectedTombstones.all { it.isTombstone }) {
            "collectedTombstones 只能是墓碑记录"
        }
    }

    /** 按 changeId 查条目。 */
    fun entry(changeId: String): IndexEntry? = entries.firstOrNull { it.changeId == changeId }

    /** 索引明文摘要（摘要链与锚点比对用）。 */
    val plainDigest: String get() = sha256Hex(SyncIndexCodec.encodeIndex(this))
}

/** 设备确认记录（devices/<deviceId>.sync）：该设备已应用到的索引世代。 */
data class DeviceAck(
    val spaceId: String,
    val deviceId: String,
    val indexGeneration: Long,
    val wallTimeEpochMilli: Long
) {
    init {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        require(deviceId.isNotBlank()) { "deviceId 不得为空" }
        require(indexGeneration >= 0) { "indexGeneration 不得为负" }
    }
}

/**
 * 本地防回滚锚点：本机已验证过的最高索引状态。远端与锚点矛盾
 * （世代倒退、同世代异摘要、已见条目无故消失/摘要变化、已见墓碑
 * 注册记录消失）一律拒绝，不跟随回滚。
 */
data class IndexAnchor(
    val generation: Long,
    /** 索引对象字节摘要（适配器 etag 约定同为内容 SHA-256）。 */
    val headDigest: String,
    val plainDigest: String,
    /** 已见条目：changeId -> (entityId, objectDigest)。 */
    val entries: Map<String, AnchorEntry>,
    /** 已见墓碑注册的实体 ID 集合。 */
    val collectedEntityIds: Set<String>,
    /** 锚点建立时的密钥世代；索引世代更高时容忍重加密摘要变化。 */
    val keyEpoch: Long = 1L,
    /** 锚点已确认的检查点序号；远端检查点倒退按回滚拒绝。 */
    val checkpointSeq: Long = 0L,
    /** 锚点已确认的检查点摘要；同序号异摘要按回滚/分叉拒绝。 */
    val checkpointDigest: String? = null
) {
    init {
        require(generation >= 1) { "generation 必须为正数" }
        require(isSha256Hex(headDigest)) { "headDigest 必须是 SHA-256 十六进制" }
        require(isSha256Hex(plainDigest)) { "plainDigest 必须是 SHA-256 十六进制" }
        require(keyEpoch >= 1) { "keyEpoch 必须为正数" }
        require(checkpointSeq >= 0) { "checkpointSeq 不得为负" }
        require(checkpointDigest == null || isSha256Hex(checkpointDigest)) {
            "checkpointDigest 非法"
        }
    }

    companion object {
        /**
         * 由已验证的索引与对象摘要建立锚点。已进入检查点的条目
         * 不再逐条登记（由检查点摘要整体锚定），锚点大小只随
         * 检查点之后的增量增长，压缩后可回收。
         */
        fun of(index: SyncIndex, headDigest: String): IndexAnchor = IndexAnchor(
            generation = index.generation,
            headDigest = headDigest,
            plainDigest = index.plainDigest,
            entries = index.entries.associate {
                it.changeId to AnchorEntry(it.entityId, it.objectDigest)
            },
            collectedEntityIds = index.collectedTombstones.map { it.entityId }.toSet(),
            keyEpoch = index.keyEpoch,
            checkpointSeq = index.checkpointSeq,
            checkpointDigest = index.checkpointDigest
        )
    }
}

/**
 * 索引检查点对象（index/checkpoint-<throughSeq>.sync）：历史条目的
 * 不可变快照。拉取时与索引头条目合并（检查点条目在前），新设备
 * 首次同步靠它拿到完整历史；已拉取设备靠游标跳过。检查点本身
 * 不含墓碑注册记录（注册记录恒保留在索引头，压缩不触碰）。
 */
data class IndexCheckpoint(
    val spaceId: String,
    val protocolVersion: Int,
    /** 本检查点覆盖到的最大条目序号（含）。 */
    val throughSeq: Long,
    val entries: List<IndexEntry>
) {
    init {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        require(protocolVersion >= 1) { "protocolVersion 必须为正数" }
        require(throughSeq >= 1) { "throughSeq 必须为正数" }
        require(entries.isNotEmpty()) { "检查点条目不得为空" }
        require(entries.all { it.seq <= throughSeq }) { "检查点条目序号越界" }
        require(entries.map { it.changeId }.distinct().size == entries.size) {
            "检查点条目 changeId 不得重复"
        }
        require(entries.map { it.seq }.distinct().size == entries.size) {
            "检查点条目 seq 不得重复"
        }
    }

    /** 检查点明文摘要（索引头与锚点锚定用）。 */
    val plainDigest: String get() = sha256Hex(SyncIndexCodec.encodeCheckpoint(this))
}

/** 锚点中的单条已见索引条目摘要。 */
data class AnchorEntry(
    val entityId: String,
    val objectDigest: String
)

/**
 * 已准备待上传对象的本地日志：对象身份（键）与本次准备字节的摘要在
 * 上传尝试之前持久化。进程崩溃/响应丢失后重试据此识别同一对象：
 * 远端已存在则读回校验语义后确认，绝不盲目覆盖；远端不存在则重新
 * 准备（加密模式生成全新 nonce，绝不复用旧 nonce 加密新字节）。
 */
data class PreparedObject(
    val key: String,
    val digest: String,
    val sizeBytes: Long
) {
    init {
        require(key.isNotBlank()) { "key 不得为空" }
        require(isSha256Hex(digest)) { "digest 必须是 SHA-256 十六进制" }
        require(sizeBytes >= 0) { "sizeBytes 不得为负" }
    }
}

/**
 * 未完成索引提交的本地日志：CAS 尝试前持久化。崩溃/响应丢失后，
 * 恢复时先读远端索引：变更已在索引中即确认出队，未在则以当前
 * 索引为基合并重试，未完成提交对拉取方始终不可见（隔离）。
 */
data class PendingCommit(
    val changeIds: List<String>,
    val baseGeneration: Long
) {
    init {
        require(changeIds.isNotEmpty()) { "changeIds 不得为空" }
        require(baseGeneration >= 0) { "baseGeneration 不得为负" }
    }
}

/**
 * 空间元数据、索引与设备确认的确定性文本编解码（与 SyncCodec 同构：
 * key=value 行、字符串 Base64、末行全文 SHA-256 校验行）。
 * 解码失败一律抛 [SyncException.Integrity]。
 */
object SyncIndexCodec {

    private const val META_HEADER = "DT-SYNC-SPACE 1"
    private const val INDEX_HEADER = "DT-SYNC-INDEX 1"
    private const val CHECKPOINT_HEADER = "DT-SYNC-INDEX-CHECKPOINT 1"
    private const val ACK_HEADER = "DT-SYNC-DEVICE-ACK 1"

    fun encodeMeta(meta: SpaceMeta): String = withChecksum(
        listOf(
            META_HEADER,
            "spaceId=${b64(meta.spaceId)}",
            "protocol=${meta.protocolVersion}",
            "encryption=${b64(meta.encryptionConfig)}",
            "createdWallTime=${meta.createdWallTimeEpochMilli}"
        )
    )

    fun decodeMeta(text: String): SpaceMeta {
        val fields = parseChecked(text, META_HEADER)
        return try {
            SpaceMeta(
                spaceId = unb64(fields.required("spaceId")),
                protocolVersion = fields.required("protocol").toInt(),
                encryptionConfig = unb64(fields.required("encryption")),
                createdWallTimeEpochMilli = fields.required("createdWallTime").toLong()
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("空间元数据解码失败", e)
        }
    }

    fun encodeIndex(index: SyncIndex): String {
        val lines = mutableListOf(
            INDEX_HEADER,
            "spaceId=${b64(index.spaceId)}",
            "protocol=${index.protocolVersion}",
            "generation=${index.generation}",
            "parentDigest=${index.parentDigest}",
            "nextSeq=${index.nextSeq}"
        )
        // 仅非默认值才写新字段：旧版本索引明文逐字不变，
        // 摘要链与已存锚点在升级后仍可比对；旧解码器忽略未知字段。
        if (index.keyEpoch > 1L) lines += "keyEpoch=${index.keyEpoch}"
        if (index.checkpointSeq > 0L) {
            lines += "checkpointSeq=${index.checkpointSeq}"
            lines += "checkpointDigest=${index.checkpointDigest}"
            lines += "checkpointCount=${index.checkpointEntryCount}"
        }
        lines += entryLines(index.entries)
        for (record in index.collectedTombstones.sortedBy { it.entityId }) {
            lines += "collected=${SyncCodec.encodeInline(SyncCodec.encodeRecord(record))}"
        }
        return withChecksum(lines)
    }

    fun decodeIndex(text: String): SyncIndex {
        val lines = checkedLines(text, INDEX_HEADER)
        return try {
            val fields = LinkedHashMap<String, String>()
            val entryLines = mutableListOf<String>()
            val blobLines = mutableListOf<String>()
            val collectedLines = mutableListOf<String>()
            for (line in lines) {
                val sep = line.indexOf('=')
                if (sep <= 0) throw SyncException.Integrity("索引字段行非法")
                when (val key = line.substring(0, sep)) {
                    "entry" -> entryLines += line.substring(sep + 1)
                    "blob" -> blobLines += line.substring(sep + 1)
                    "collected" -> collectedLines += line.substring(sep + 1)
                    else -> fields[key] = line.substring(sep + 1)
                }
            }
            val entries = parseEntries(entryLines, blobLines)
            SyncIndex(
                spaceId = unb64(fields.required("spaceId")),
                protocolVersion = fields.required("protocol").toInt(),
                generation = fields.required("generation").toLong(),
                parentDigest = fields.required("parentDigest"),
                nextSeq = fields.required("nextSeq").toLong(),
                entries = entries.sortedBy { it.seq },
                collectedTombstones = collectedLines.map {
                    SyncCodec.decodeRecord(SyncCodec.decodeInline(it))
                },
                keyEpoch = fields["keyEpoch"]?.toLong() ?: 1L,
                checkpointSeq = fields["checkpointSeq"]?.toLong() ?: 0L,
                checkpointDigest = fields["checkpointDigest"],
                checkpointEntryCount = fields["checkpointCount"]?.toInt() ?: 0
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("索引解码失败", e)
        }
    }

    fun encodeCheckpoint(checkpoint: IndexCheckpoint): String {
        val lines = mutableListOf(
            CHECKPOINT_HEADER,
            "spaceId=${b64(checkpoint.spaceId)}",
            "protocol=${checkpoint.protocolVersion}",
            "throughSeq=${checkpoint.throughSeq}"
        )
        lines += entryLines(checkpoint.entries)
        return withChecksum(lines)
    }

    fun decodeCheckpoint(text: String): IndexCheckpoint {
        val lines = checkedLines(text, CHECKPOINT_HEADER)
        return try {
            val fields = LinkedHashMap<String, String>()
            val entryLines = mutableListOf<String>()
            val blobLines = mutableListOf<String>()
            for (line in lines) {
                val sep = line.indexOf('=')
                if (sep <= 0) throw SyncException.Integrity("检查点字段行非法")
                when (val key = line.substring(0, sep)) {
                    "entry" -> entryLines += line.substring(sep + 1)
                    "blob" -> blobLines += line.substring(sep + 1)
                    else -> fields[key] = line.substring(sep + 1)
                }
            }
            IndexCheckpoint(
                spaceId = unb64(fields.required("spaceId")),
                protocolVersion = fields.required("protocol").toInt(),
                throughSeq = fields.required("throughSeq").toLong(),
                entries = parseEntries(entryLines, blobLines).sortedBy { it.seq }
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("检查点解码失败", e)
        }
    }

    /** 条目与 blob 引用的确定性行编码（索引头与检查点共用）。 */
    private fun entryLines(entries: List<IndexEntry>): List<String> = buildList {
        for (entry in entries.sortedBy { it.seq }) {
            add("entry=" + listOf(
                entry.seq.toString(),
                entry.addedGeneration.toString(),
                b64(entry.changeId),
                b64(entry.entityId),
                entry.kind.name,
                if (entry.tombstone) "1" else "0",
                entry.objectDigest,
                entry.sizeBytes.toString()
            ).joinToString(";"))
            for (blob in entry.blobs) {
                add("blob=" + listOf(
                    b64(entry.changeId),
                    blob.objectId,
                    blob.objectDigest,
                    blob.sizeBytes.toString()
                ).joinToString(";"))
            }
        }
    }

    /** 解析 entry/blob 行；blob 引用不存在的条目按完整性失败。 */
    private fun parseEntries(
        entryLines: List<String>,
        blobLines: List<String>
    ): List<IndexEntry> {
        val blobsByChange = mutableMapOf<String, MutableList<BlobRef>>()
        for (blobLine in blobLines) {
            val parts = blobLine.split(";")
            require(parts.size == 4) { "blob 行字段不足" }
            val changeId = unb64(parts[0])
            blobsByChange.getOrPut(changeId) { mutableListOf() } += BlobRef(
                objectId = parts[1],
                objectDigest = parts[2],
                sizeBytes = parts[3].toLong()
            )
        }
        val entries = entryLines.map { entryLine ->
            val parts = entryLine.split(";")
            require(parts.size == 8) { "entry 行字段不足" }
            val changeId = unb64(parts[2])
            IndexEntry(
                seq = parts[0].toLong(),
                addedGeneration = parts[1].toLong(),
                changeId = changeId,
                entityId = unb64(parts[3]),
                kind = EntityKind.valueOf(parts[4]),
                tombstone = parts[5] == "1",
                objectDigest = parts[6],
                sizeBytes = parts[7].toLong(),
                blobs = blobsByChange[changeId] ?: emptyList()
            )
        }
        val knownChangeIds = entries.map { it.changeId }.toSet()
        if (blobsByChange.keys.any { it !in knownChangeIds }) {
            throw SyncException.Integrity("索引 blob 引用了不存在的变更条目")
        }
        return entries
    }

    fun encodeAck(ack: DeviceAck): String = withChecksum(
        listOf(
            ACK_HEADER,
            "spaceId=${b64(ack.spaceId)}",
            "deviceId=${b64(ack.deviceId)}",
            "indexGeneration=${ack.indexGeneration}",
            "wallTime=${ack.wallTimeEpochMilli}"
        )
    )

    fun decodeAck(text: String): DeviceAck {
        val fields = parseChecked(text, ACK_HEADER)
        return try {
            DeviceAck(
                spaceId = unb64(fields.required("spaceId")),
                deviceId = unb64(fields.required("deviceId")),
                indexGeneration = fields.required("indexGeneration").toLong(),
                wallTimeEpochMilli = fields.required("wallTime").toLong()
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("设备确认记录解码失败", e)
        }
    }

    // ---- 内部实现（与 SyncCodec 同构的校验行格式） ----

    private fun withChecksum(lines: List<String>): String {
        val body = lines.joinToString("\n")
        return body + "\nsha256=" + sha256Hex(body)
    }

    /** 校验头与校验行，返回中间字段行。 */
    private fun checkedLines(text: String, header: String): List<String> {
        val normalized = text.trimEnd('\n', '\r')
        val lines = normalized.split("\n")
        if (lines.size < 2 || lines.first() != header) {
            throw SyncException.Integrity("对象头非法，期望 $header")
        }
        val checksumLine = lines.last()
        if (!checksumLine.startsWith("sha256=")) {
            throw SyncException.Integrity("对象缺少校验行")
        }
        val body = lines.dropLast(1).joinToString("\n")
        if (sha256Hex(body) != checksumLine.removePrefix("sha256=")) {
            throw SyncException.Integrity("对象校验和不符，数据已损坏")
        }
        return lines.subList(1, lines.size - 1)
    }

    private fun parseChecked(text: String, header: String): Map<String, String> {
        val fields = LinkedHashMap<String, String>()
        for (line in checkedLines(text, header)) {
            val sep = line.indexOf('=')
            if (sep <= 0) throw SyncException.Integrity("字段行非法")
            fields[line.substring(0, sep)] = line.substring(sep + 1)
        }
        return fields
    }

    private fun Map<String, String>.required(key: String): String =
        this[key] ?: throw SyncException.Integrity("缺少字段: $key")

    private fun b64(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun unb64(value: String): String = try {
        String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8)
    } catch (e: IllegalArgumentException) {
        throw SyncException.Integrity("Base64 字段非法", e)
    }
}

/**
 * 索引头/检查点明文的 gzip 压缩层（存储与传输共用同一份字节）。
 *
 * 位置在加密之内：明文先压缩再加密/落盘，[SyncIndex.plainDigest]
 * 与检查点摘要仍按未压缩确定性文本计算，摘要链与本地锚点语义
 * 不变。读取按 gzip 魔数识别，旧版未压缩索引原样通过（向后
 * 兼容）；小索引不压缩，避免无谓改变小空间的对象形态，也让
 * 旧版本客户端在索引还小时仍可读。解压设上限防压缩炸弹，
 * 损坏/超限按完整性失败隔离，不把半成品交给解码器。
 */
object SyncIndexCompression {

    /** 明文小于此值不压缩（收益抵不过形态变化）。 */
    const val MIN_COMPRESS_BYTES: Int = 4096

    /** 解压后明文上限：约三十万条索引条目，远超单人日记规模。 */
    const val MAX_PLAIN_BYTES: Int = 64 * 1024 * 1024

    fun isGzip(bytes: ByteArray): Boolean =
        bytes.size >= 2 &&
            bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()

    /** 压缩明文文本；太小或压不小则原样返回 UTF-8 字节。 */
    fun pack(text: String): ByteArray {
        val plain = text.toByteArray(StandardCharsets.UTF_8)
        if (plain.size < MIN_COMPRESS_BYTES) return plain
        val out = ByteArrayOutputStream(plain.size / 4)
        GZIPOutputStream(out).use { it.write(plain) }
        val packed = out.toByteArray()
        // 压完不明显更小就不换形态（随机内容/已压缩内容）。
        return if (packed.size < plain.size * 9 / 10) packed else plain
    }

    /** 还原明文文本；非 gzip 字节按旧版未压缩文本直接解码。 */
    fun unpack(bytes: ByteArray): String {
        if (!isGzip(bytes)) return String(bytes, StandardCharsets.UTF_8)
        val out = ByteArrayOutputStream()
        try {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (out.size() + read > MAX_PLAIN_BYTES) {
                        throw SyncException.Integrity(
                            "索引解压后超过上限，已隔离"
                        )
                    }
                    out.write(buffer, 0, read)
                }
            }
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("索引 gzip 解压失败，已隔离", e)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }
}
