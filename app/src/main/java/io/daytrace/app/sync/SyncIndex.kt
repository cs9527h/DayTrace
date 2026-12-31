package io.daytrace.app.sync

import java.nio.charset.StandardCharsets
import java.util.Base64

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
    val collectedTombstones: List<VersionedRecord> = emptyList()
) {
    init {
        require(spaceId.isNotBlank()) { "spaceId 不得为空" }
        require(protocolVersion >= 1) { "protocolVersion 必须为正数" }
        require(generation >= 1) { "generation 必须为正数" }
        require(parentDigest == "-" || isSha256Hex(parentDigest)) { "parentDigest 非法" }
        require(nextSeq >= 1) { "nextSeq 必须为正数" }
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
    val collectedEntityIds: Set<String>
) {
    init {
        require(generation >= 1) { "generation 必须为正数" }
        require(isSha256Hex(headDigest)) { "headDigest 必须是 SHA-256 十六进制" }
        require(isSha256Hex(plainDigest)) { "plainDigest 必须是 SHA-256 十六进制" }
    }

    companion object {
        /** 由已验证的索引与对象摘要建立锚点。 */
        fun of(index: SyncIndex, headDigest: String): IndexAnchor = IndexAnchor(
            generation = index.generation,
            headDigest = headDigest,
            plainDigest = index.plainDigest,
            entries = index.entries.associate {
                it.changeId to AnchorEntry(it.entityId, it.objectDigest)
            },
            collectedEntityIds = index.collectedTombstones.map { it.entityId }.toSet()
        )
    }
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
        for (entry in index.entries.sortedBy { it.seq }) {
            lines += "entry=" + listOf(
                entry.seq.toString(),
                entry.addedGeneration.toString(),
                b64(entry.changeId),
                b64(entry.entityId),
                entry.kind.name,
                if (entry.tombstone) "1" else "0",
                entry.objectDigest,
                entry.sizeBytes.toString()
            ).joinToString(";")
            for (blob in entry.blobs) {
                lines += "blob=" + listOf(
                    b64(entry.changeId),
                    blob.objectId,
                    blob.objectDigest,
                    blob.sizeBytes.toString()
                ).joinToString(";")
            }
        }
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
            SyncIndex(
                spaceId = unb64(fields.required("spaceId")),
                protocolVersion = fields.required("protocol").toInt(),
                generation = fields.required("generation").toLong(),
                parentDigest = fields.required("parentDigest"),
                nextSeq = fields.required("nextSeq").toLong(),
                entries = entries.sortedBy { it.seq },
                collectedTombstones = collectedLines.map {
                    SyncCodec.decodeRecord(SyncCodec.decodeInline(it))
                }
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("索引解码失败", e)
        }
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
