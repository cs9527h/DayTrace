package io.daytrace.app.sync

import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/**
 * 同步核心数据模型（纯 Kotlin，仅依赖 java.*，可在 JVM 单元测试中直接运行）。
 *
 * 语义总则（与 docs/SYNC_ARCHITECTURE.md 对齐）：
 * - 冲突判定只看版本向量表示的因果关系，墙钟时间（wallTime）仅用于展示，
 *   永不参与谁覆盖谁的判定，时钟偏差不能导致数据丢失。
 * - 删除是墓碑变更（payload 为 null），不是物理删除；墓碑保留到全部设备
 *   确认且保留期已过才可回收（见 SyncReplica.canCollectTombstone）。
 * - 并发修改保留全部版本进入冲突，禁止按时间戳自动选胜者。
 */

/** 实体种类：日记条目、邮票标记、外观设置。 */
enum class EntityKind {
    /** 日记条目，entityId 为条目 UUID。 */
    ENTRY,

    /** 某一天的邮票标记，entityId 约定为日期 ISO 字符串（如 2026-12-31）。 */
    STAMP,

    /** 外观设置，entityId 约定为固定值（如 "appearance"），一份逻辑单例。 */
    APPEARANCE,

    /** 个人资料（昵称+头像），entityId 固定 "profile"。 */
    PROFILE
}

/** 同步载荷的公共父类型；具体种类必须与 [SyncChange.kind] 一致。 */
sealed interface SyncPayload {
    /** 本载荷对应的实体种类。 */
    val kind: EntityKind
}

/**
 * 日记条目载荷。
 *
 * @property text 正文。
 * @property epochMilli 条目时间（毫秒纪元），是业务时间而非同步判定时间。
 * @property zoneId 条目所属时区 ID（如 Asia/Shanghai），与 [epochMilli] 一起还原本地日期。
 * @property photoHashes 照片内容 SHA-256 十六进制哈希的有序列表，顺序即展示顺序；
 *   照片本体单独同步、不在变更对象内嵌。明文哈希只存在于本地与加密后的
 *   变更元数据中：加密模式下远端附件键是 HMAC 密钥化标识（见
 *   SyncCrypto.blobObjectId），明文哈希永不出现在远端键或未加密字段中；
 *   未加密模式下渠道本就能读内容，才允许用明文哈希作附件键去重。
 * @property tags 标签列表（有序、去重由调用方保证）。
 * @property mood 心情标记，空字符串表示未设置。
 * @property weather 天气标记，空字符串表示未设置。
 * @property favorite 是否收藏。
 * @property trashed 是否在回收站；进回收站是普通版本变更，永久删除才产生墓碑。
 */
data class EntryPayload(
    val text: String,
    val epochMilli: Long,
    val zoneId: String,
    val photoHashes: List<String> = emptyList(),
    val tags: List<String> = emptyList(),
    val mood: String = "",
    val weather: String = "",
    val favorite: Boolean = false,
    val trashed: Boolean = false
) : SyncPayload {
    override val kind: EntityKind get() = EntityKind.ENTRY

    init {
        require(zoneId.isNotBlank()) { "zoneId 不得为空" }
        require(photoHashes.all { isSha256Hex(it) }) { "photoHashes 必须是 SHA-256 十六进制哈希" }
    }
}

/**
 * 邮票标记载荷。
 *
 * @property dateIso 日期 ISO 字符串（yyyy-MM-dd），应与 entityId 一致。
 * @property stampId 邮票稳定 ID（见 Stamps.kt 的 stampIds），永不重排、永不复用；
 *   取消标记用墓碑变更表达，不用空字符串冒充。
 */
data class StampPayload(
    val dateIso: String,
    val stampId: String
) : SyncPayload {
    override val kind: EntityKind get() = EntityKind.STAMP

    init {
        require(dateIso.isNotBlank()) { "dateIso 不得为空" }
        require(stampId.isNotBlank()) { "stampId 不得为空，取消标记请用墓碑变更" }
    }
}

/**
 * 外观设置载荷：可选外观键值对。
 *
 * 只同步用户显式设置过的键；缺失的键表示「未设置/用默认」，不是「删除」。
 * 值一律为字符串，由上层负责类型编解码，保持协议与 UI 解耦。
 */
/** 个人资料载荷：昵称 + 头像 JPEG 的 Base64（已压缩，空表示无头像）。 */
data class ProfilePayload(
    val nickname: String = "",
    val avatarBase64: String = ""
) : SyncPayload {
    override val kind: EntityKind get() = EntityKind.PROFILE
    init {
        require(nickname.length <= 64) { "昵称过长" }
        require(avatarBase64.length <= 700_000) { "头像过大" }
    }
}

data class AppearancePayload(
    val values: Map<String, String> = emptyMap()
) : SyncPayload {
    override val kind: EntityKind get() = EntityKind.APPEARANCE

    init {
        require(values.keys.all { it.isNotBlank() }) { "外观键不得为空" }
    }
}

/** 两个版本向量之间的因果关系。 */
enum class VectorRelation {
    /** 完全相等：同一因果位置。 */
    EQUAL,

    /** 本向量支配对方：本版本在因果上更新，可直接取代对方。 */
    DOMINATES,

    /** 本向量被对方支配：本版本已过时，应跳过。 */
    DOMINATED_BY,

    /** 互不支配：并发修改，必须进入冲突保留双版本。 */
    CONCURRENT
}

/**
 * 版本向量：deviceId -> 该设备已产生的变更计数。
 *
 * 不变量：计数恒为正数，零计数不存储；键按字典序规范化，保证相等性与
 * 序列化结果确定。空向量表示「从未有过任何版本」。
 */
data class VersionVector(
    val entries: Map<String, Long> = emptyMap()
) {
    init {
        require(entries.keys.all { it.isNotBlank() }) { "deviceId 不得为空" }
        require(entries.values.all { it > 0L }) { "版本计数必须为正数" }
    }

    /** 是否为空向量（无任何设备计数）。 */
    val isEmpty: Boolean get() = entries.isEmpty()

    /** 某设备的计数，未出现视为 0。 */
    operator fun get(deviceId: String): Long = entries[deviceId] ?: 0L

    /** 与 [other] 的因果关系。 */
    fun relationTo(other: VersionVector): VectorRelation {
        var greater = false
        var lesser = false
        for (device in entries.keys + other.entries.keys) {
            val mine = this[device]
            val theirs = other[device]
            if (mine > theirs) greater = true
            if (mine < theirs) lesser = true
        }
        return when {
            greater && lesser -> VectorRelation.CONCURRENT
            greater -> VectorRelation.DOMINATES
            lesser -> VectorRelation.DOMINATED_BY
            else -> VectorRelation.EQUAL
        }
    }

    /** 是否支配 [other]（处处不小于且至少一处严格大于）。相等不算支配。 */
    fun dominates(other: VersionVector): Boolean =
        relationTo(other) == VectorRelation.DOMINATES

    /** 是否被 [other] 支配。 */
    fun isDominatedBy(other: VersionVector): Boolean =
        relationTo(other) == VectorRelation.DOMINATED_BY

    /** 是否与 [other] 并发（互不支配且不相等）。 */
    fun isConcurrentWith(other: VersionVector): Boolean =
        relationTo(other) == VectorRelation.CONCURRENT

    /** 是否处处不小于 [other]（支配或相等），即因果上已包含对方。 */
    fun covers(other: VersionVector): Boolean =
        entries.keys.union(other.entries.keys).all { this[it] >= other[it] }

    /** 逐设备取最大值合并，结果同时覆盖两个向量。 */
    fun merge(other: VersionVector): VersionVector {
        val merged = sortedMapOf<String, Long>()
        for (device in entries.keys + other.entries.keys) {
            merged[device] = maxOf(this[device], other[device])
        }
        return VersionVector(merged)
    }

    /** 本设备计数加一，产生一个因果上更新的向量。 */
    fun increment(deviceId: String): VersionVector {
        require(deviceId.isNotBlank()) { "deviceId 不得为空" }
        val next = entries.toSortedMap()
        next[deviceId] = this[deviceId] + 1L
        return VersionVector(next)
    }

    companion object {
        /** 空向量。 */
        val EMPTY: VersionVector = VersionVector()

        /** 由若干 deviceId->计数 对构造（自动排序规范化）。 */
        fun of(vararg pairs: Pair<String, Long>): VersionVector =
            VersionVector(pairs.toMap().toSortedMap())
    }
}

/**
 * 一条不可变同步变更。推送重试重放同一变更对象，永不改内容、永不换 ID。
 *
 * @property changeId 全局唯一变更 ID，同时是推送幂等键的来源。
 * @property entityId 实体稳定 ID，创建后永不变更、永不复用。
 * @property kind 实体种类。
 * @property deviceId 产生本变更的设备 ID。
 * @property vector 本变更产生后的版本向量（含本设备本次计数）。
 * @property payload 三选一载荷（与 [kind] 对应）；null 表示墓碑（永久删除）。
 * @property wallTimeEpochMilli 产生时的墙钟时间，仅供展示与诊断，不参与冲突判定。
 * @property protocolVersion 同步协议版本；遇到高于本机支持的版本必须暂停拉取并提示升级，
 *   不得跳过、不得部分应用（见 SyncReplica.applyRemote）。
 */
data class SyncChange(
    val changeId: String,
    val entityId: String,
    val kind: EntityKind,
    val deviceId: String,
    val vector: VersionVector,
    val payload: SyncPayload?,
    val wallTimeEpochMilli: Long,
    val protocolVersion: Int = CURRENT_PROTOCOL_VERSION
) {
    init {
        require(changeId.isNotBlank()) { "changeId 不得为空" }
        require(entityId.isNotBlank()) { "entityId 不得为空" }
        require(deviceId.isNotBlank()) { "deviceId 不得为空" }
        require(protocolVersion >= 1) { "protocolVersion 必须为正数" }
        require(payload == null || payload.kind == kind) { "载荷种类与实体种类不一致" }
    }

    /** 是否为墓碑变更（永久删除）。 */
    val isTombstone: Boolean get() = payload == null

    companion object {
        /** 本机当前支持的同步协议版本。 */
        const val CURRENT_PROTOCOL_VERSION: Int = 1
    }
}

/**
 * 某实体在本地副本中的当前版本（或冲突中的一个分支版本）。
 *
 * @property payload null 表示墓碑：实体已永久删除，但记录保留以阻止旧副本复活。
 * @property lastChangeId 产生本版本的变更 ID。
 * @property lastDeviceId 产生本版本的设备 ID。
 * @property wallTimeEpochMilli 产生本版本的墙钟时间，仅展示。
 */
data class VersionedRecord(
    val entityId: String,
    val kind: EntityKind,
    val vector: VersionVector,
    val payload: SyncPayload?,
    val lastChangeId: String,
    val lastDeviceId: String,
    val wallTimeEpochMilli: Long
) {
    init {
        require(entityId.isNotBlank()) { "entityId 不得为空" }
        require(lastChangeId.isNotBlank()) { "lastChangeId 不得为空" }
        require(lastDeviceId.isNotBlank()) { "lastDeviceId 不得为空" }
        require(payload == null || payload.kind == kind) { "载荷种类与实体种类不一致" }
    }

    /** 是否为墓碑。 */
    val isTombstone: Boolean get() = payload == null

    companion object {
        /** 由一条变更得到其对应的版本记录。 */
        fun fromChange(change: SyncChange): VersionedRecord = VersionedRecord(
            entityId = change.entityId,
            kind = change.kind,
            vector = change.vector,
            payload = change.payload,
            lastChangeId = change.changeId,
            lastDeviceId = change.deviceId,
            wallTimeEpochMilli = change.wallTimeEpochMilli
        )
    }
}

/**
 * 一个实体的同步冲突：保留全部并发版本，不丢任何一方的文字。
 *
 * [local] 是冲突发生时本地已有的版本，[remote] 是引发冲突的远端版本；
 * 若之后又有与两者都并发的第三个版本到达，追加到 [extraVersions]。
 * 解决冲突时生成同时覆盖全部版本向量的新变更（见 SyncReplica.resolveConflict）。
 */
data class SyncConflict(
    val entityId: String,
    val kind: EntityKind,
    val local: VersionedRecord,
    val remote: VersionedRecord,
    val extraVersions: List<VersionedRecord> = emptyList()
) {
    init {
        require(entityId.isNotBlank()) { "entityId 不得为空" }
        require(listOf(local, remote).plus(extraVersions).all {
            it.entityId == entityId && it.kind == kind
        }) { "冲突版本必须属于同一实体" }
    }

    /** 全部保留的并发版本（至少两个）。 */
    val versions: List<VersionedRecord> get() = listOf(local, remote) + extraVersions

    /** 是否包含墓碑版本（删除与并发编辑相遇）。 */
    val involvesTombstone: Boolean get() = versions.any { it.isTombstone }
}

/**
 * 同步状态机。引擎在状态间转换并通过 SyncEngine.onStateChange 通知上层；
 * [CONFLICTED] 与 [FAILED] 都是可恢复状态，不阻塞离线编辑。
 */
enum class SyncState {
    /** 空闲：无进行中的同步。 */
    IDLE,

    /** 正在推送 outbox。 */
    PUSHING,

    /** 正在拉取远端变更。 */
    PULLING,

    /** 同步完成但存在待用户解决的冲突。 */
    CONFLICTED,

    /** 本轮同步有失败（队列保留，可重试）。 */
    FAILED,

    /** 渠道能力不满足（如不支持条件写），已拒绝多设备写入。 */
    BLOCKED
}

/** 计算字节数组的 SHA-256 小写十六进制摘要。 */
fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

/** 计算字符串 UTF-8 字节的 SHA-256 小写十六进制摘要。 */
fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

/** 判断字符串是否为 64 位小写十六进制 SHA-256 摘要。 */
fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

/** 明文照片对象可用的扩展名（按魔数嗅探结果，网盘可直接预览）。 */
val PHOTO_EXTENSIONS: List<String> = listOf("jpg", "png", "gif", "webp", "heic")

/**
 * 按文件头魔数嗅探照片扩展名（不带点）：JPEG/PNG/GIF/WebP/HEIC，
 * 认不出回退 jpg。只需前 12 字节，流式上传可只读文件头。
 */
fun sniffPhotoExtension(head: ByteArray): String {
    fun u(i: Int): Int = if (i < head.size) head[i].toInt() and 0xFF else -1
    fun ascii(from: Int, text: String): Boolean =
        head.size >= from + text.length &&
            text.indices.all { head[from + it] == text[it].code.toByte() }
    return when {
        u(0) == 0xFF && u(1) == 0xD8 && u(2) == 0xFF -> "jpg"
        u(0) == 0x89 && ascii(1, "PNG") && u(4) == 0x0D && u(5) == 0x0A &&
            u(6) == 0x1A && u(7) == 0x0A -> "png"
        ascii(0, "GIF87a") || ascii(0, "GIF89a") -> "gif"
        ascii(0, "RIFF") && ascii(8, "WEBP") -> "webp"
        ascii(4, "ftyp") && listOf("heic", "heix", "hevc", "hevx", "mif1", "mif2", "msf1")
            .any { ascii(8, it) } -> "heic"
        else -> "jpg"
    }
}

/**
 * 确定性文本序列化：每行 key=value，字符串字段一律 Base64（标准字母表、带填充），
 * 集合字段按固定顺序展开，末行附全文 SHA-256 校验行。同一对象永远编码出同一字节串，
 * 可直接用作内容寻址与完整性校验。不使用 org.json，保证 JVM 单测可跑。
 *
 * 解码失败（格式错误或校验不符）抛 [SyncException.Integrity]，调用方应隔离该对象、
 * 保持本地数据不变，不得用损坏数据覆盖本地完好副本。
 */
object SyncCodec {

    private const val CHANGE_HEADER = "DT-SYNC-CHANGE 1"
    private const val RECORD_HEADER = "DT-SYNC-RECORD 1"

    /** 编码一条变更为确定性文本（UTF-8 字节即远端对象内容，加密钩子在此之后作用）。 */
    fun encodeChange(change: SyncChange): String {
        val lines = mutableListOf(
            CHANGE_HEADER,
            "protocol=${change.protocolVersion}",
            "changeId=${b64(change.changeId)}",
            "entityId=${b64(change.entityId)}",
            "kind=${change.kind.name}",
            "deviceId=${b64(change.deviceId)}",
            "vector=${encodeVector(change.vector)}",
            "wallTime=${change.wallTimeEpochMilli}"
        )
        lines += encodePayload(change.payload)
        return withChecksum(lines)
    }

    /**
     * 编码为网盘可直接预览的 Markdown（明文模式 changes/<id>.md）：
     * 日记为日期标题 + 正文 + 照片相对链接，非日记/墓碑只有注释。
     * 权威内容仍是 HTML 注释内嵌的原 codec 文本（自带校验和），
     * 可见部分只是给人看的副本，解码不依赖它、改它不影响数据。
     * [photoObjectIds] 为照片哈希 -> 远端对象名（含扩展名），
     * 缺失时按 <hash>.jpg 链接（仅影响预览链接，不影响解码）。
     */
    fun encodeChangeMarkdown(
        change: SyncChange,
        photoObjectIds: Map<String, String> = emptyMap()
    ): String {
        val codec = encodeChange(change)
        val payload = change.payload as? EntryPayload
            ?: return "<!-- daytrace-sync\n$codec\n-->\n"
        val date = try {
            java.time.Instant.ofEpochMilli(payload.epochMilli)
                .atZone(java.time.ZoneId.of(payload.zoneId)).toLocalDate()
        } catch (_: Exception) {
            java.time.Instant.ofEpochMilli(payload.epochMilli)
                .atZone(java.time.ZoneOffset.UTC).toLocalDate()
        }
        val body = StringBuilder()
        body.append("# ").append(date).append(" 日记\n\n")
        if (payload.text.isNotEmpty()) body.append(payload.text).append("\n")
        payload.photoHashes.forEach { hash ->
            val objectId = photoObjectIds[hash] ?: "$hash.jpg"
            body.append("\n![照片](../blobs/").append(objectId).append(")\n")
        }
        body.append("\n<!-- daytrace-sync\n").append(codec).append("\n-->\n")
        return body.toString()
    }

    /**
     * 取出 Markdown 变更中内嵌的原 codec 文本；纯 codec 文本原样
     * 返回；两者都不是返回 null。取最后一个标记：正文里出现同名
     * 注释也不会盖掉文件末尾的权威副本。
     */
    fun embeddedChangeCodec(text: String): String? {
        val trimmed = text.trimEnd('\n', '\r')
        if (trimmed.startsWith(CHANGE_HEADER)) return trimmed
        val marker = "<!-- daytrace-sync\n"
        val start = trimmed.lastIndexOf(marker)
        if (start < 0 || !trimmed.endsWith("\n-->")) return null
        val codec = trimmed.substring(start + marker.length, trimmed.length - 4)
        return codec.takeIf { it.startsWith(CHANGE_HEADER) }
    }

    /** 解码一条变更（原 codec 文本与 Markdown 包装都认）；校验不符抛 [SyncException.Integrity]。 */
    fun decodeChange(text: String): SyncChange {
        val codec = embeddedChangeCodec(text)
            ?: throw SyncException.Integrity("变更对象格式非法")
        val fields = parseChecked(codec, CHANGE_HEADER)
        return try {
            SyncChange(
                changeId = unb64(fields.required("changeId")),
                entityId = unb64(fields.required("entityId")),
                kind = EntityKind.valueOf(fields.required("kind")),
                deviceId = unb64(fields.required("deviceId")),
                vector = decodeVector(fields.required("vector")),
                payload = decodePayload(fields),
                wallTimeEpochMilli = fields.required("wallTime").toLong(),
                protocolVersion = fields.required("protocol").toInt()
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("变更对象解码失败: ${e.message}", e)
        }
    }

    /** 编码一条版本记录（本地副本持久化用，格式与变更同构）。 */
    fun encodeRecord(record: VersionedRecord): String {
        val lines = mutableListOf(
            RECORD_HEADER,
            "entityId=${b64(record.entityId)}",
            "kind=${record.kind.name}",
            "vector=${encodeVector(record.vector)}",
            "lastChangeId=${b64(record.lastChangeId)}",
            "lastDeviceId=${b64(record.lastDeviceId)}",
            "wallTime=${record.wallTimeEpochMilli}"
        )
        lines += encodePayload(record.payload)
        return withChecksum(lines)
    }

    /** 解码一条版本记录；校验不符时抛 [SyncException.Integrity]。 */
    fun decodeRecord(text: String): VersionedRecord {
        val fields = parseChecked(text, RECORD_HEADER)
        return try {
            VersionedRecord(
                entityId = unb64(fields.required("entityId")),
                kind = EntityKind.valueOf(fields.required("kind")),
                vector = decodeVector(fields.required("vector")),
                payload = decodePayload(fields),
                lastChangeId = unb64(fields.required("lastChangeId")),
                lastDeviceId = unb64(fields.required("lastDeviceId")),
                wallTimeEpochMilli = fields.required("wallTime").toLong()
            )
        } catch (e: SyncException) {
            throw e
        } catch (e: Exception) {
            throw SyncException.Integrity("版本记录解码失败: ${e.message}", e)
        }
    }

    /** 把任意文本压成单行 Base64（本地快照内嵌子对象用）。 */
    fun encodeInline(text: String): String = b64(text)

    /** 还原 [encodeInline] 的单行 Base64。 */
    fun decodeInline(value: String): String = unb64(value)

    // ---- 内部实现 ----

    private fun encodePayload(payload: SyncPayload?): List<String> = when (payload) {
        null -> listOf("payload=TOMBSTONE")
        is EntryPayload -> buildList {
            add("payload=ENTRY")
            add("entry.text=${b64(payload.text)}")
            add("entry.epochMilli=${payload.epochMilli}")
            add("entry.zoneId=${b64(payload.zoneId)}")
            add("entry.photoCount=${payload.photoHashes.size}")
            payload.photoHashes.forEachIndexed { i, hash -> add("entry.photo.$i=$hash") }
            add("entry.tagCount=${payload.tags.size}")
            payload.tags.forEachIndexed { i, tag -> add("entry.tag.$i=${b64(tag)}") }
            add("entry.mood=${b64(payload.mood)}")
            add("entry.weather=${b64(payload.weather)}")
            add("entry.favorite=${if (payload.favorite) 1 else 0}")
            add("entry.trashed=${if (payload.trashed) 1 else 0}")
        }
        is StampPayload -> listOf(
            "payload=STAMP",
            "stamp.dateIso=${b64(payload.dateIso)}",
            "stamp.stampId=${b64(payload.stampId)}"
        )
        is ProfilePayload -> listOf(
            "payload=PROFILE",
            "profile.nickname=${b64(payload.nickname)}",
            "profile.avatar=${payload.avatarBase64}"
        )
        is AppearancePayload -> buildList {
            add("payload=APPEARANCE")
            val sorted = payload.values.toSortedMap()
            add("appearance.count=${sorted.size}")
            sorted.entries.forEachIndexed { i, (key, value) ->
                add("appearance.key.$i=${b64(key)}")
                add("appearance.value.$i=${b64(value)}")
            }
        }
    }

    private fun decodePayload(fields: Map<String, String>): SyncPayload? =
        when (val type = fields.required("payload")) {
            "TOMBSTONE" -> null
            "ENTRY" -> EntryPayload(
                text = unb64(fields.required("entry.text")),
                epochMilli = fields.required("entry.epochMilli").toLong(),
                zoneId = unb64(fields.required("entry.zoneId")),
                photoHashes = readIndexed(fields, "entry.photoCount", "entry.photo."),
                tags = readIndexed(fields, "entry.tagCount", "entry.tag.").map { unb64(it) },
                mood = unb64(fields.required("entry.mood")),
                weather = unb64(fields.required("entry.weather")),
                favorite = fields.required("entry.favorite") == "1",
                trashed = fields.required("entry.trashed") == "1"
            )
            "STAMP" -> StampPayload(
                dateIso = unb64(fields.required("stamp.dateIso")),
                stampId = unb64(fields.required("stamp.stampId"))
            )
            "PROFILE" -> ProfilePayload(
                nickname = unb64(fields.required("profile.nickname")),
                avatarBase64 = fields.required("profile.avatar")
            )
            "APPEARANCE" -> {
                val count = fields.required("appearance.count").toInt()
                require(count >= 0) { "appearance.count 不得为负" }
                val values = sortedMapOf<String, String>()
                for (i in 0 until count) {
                    values[unb64(fields.required("appearance.key.$i"))] =
                        unb64(fields.required("appearance.value.$i"))
                }
                AppearancePayload(values)
            }
            else -> throw SyncException.Integrity("未知载荷类型: $type")
        }

    private fun readIndexed(
        fields: Map<String, String>,
        countKey: String,
        prefix: String
    ): List<String> {
        val count = fields.required(countKey).toInt()
        require(count >= 0) { "$countKey 不得为负" }
        return (0 until count).map { fields.required("$prefix$it") }
    }

    /** 编码版本向量为确定性文本（索引/墓碑注册表共用）。 */
    fun encodeVector(vector: VersionVector): String =
        vector.entries.toSortedMap().entries
            .joinToString(",") { (device, count) -> "${b64(device)}:$count" }

    /** 解码 [encodeVector] 的确定性文本（本地版本信息表共用）。 */
    fun decodeVector(value: String): VersionVector {
        if (value.isEmpty()) return VersionVector.EMPTY
        val entries = sortedMapOf<String, Long>()
        for (part in value.split(",")) {
            val sep = part.lastIndexOf(':')
            require(sep > 0) { "版本向量字段非法" }
            entries[unb64(part.substring(0, sep))] = part.substring(sep + 1).toLong()
        }
        return VersionVector(entries)
    }

    private fun withChecksum(lines: List<String>): String {
        val body = lines.joinToString("\n")
        return body + "\nsha256=" + sha256Hex(body)
    }

    private fun parseChecked(text: String, header: String): Map<String, String> {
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
        val fields = LinkedHashMap<String, String>()
        for (line in lines.subList(1, lines.size - 1)) {
            val sep = line.indexOf('=')
            if (sep <= 0) throw SyncException.Integrity("字段行非法: $line")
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
