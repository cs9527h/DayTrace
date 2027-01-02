package io.daytrace.app.sync

import io.daytrace.app.Appearance
import io.daytrace.app.Entry
import io.daytrace.app.tagList
import java.time.LocalDate

/**
 * 业务层与同步状态机之间的桥接（纯 Kotlin，JVM 可测）。
 *
 * 业务表是唯一事实源：本文件只负责「业务对象 -> 同步载荷」与
 * 「同步载荷 -> 业务对象」的无损映射，以及本地变更的去重判定与
 * 首次加入空间的分类。落盘与同事务提交由 Store 负责。
 *
 * 稳定 ID 约定：
 * - 日记 entityId = Entry.id（UUID，创建后永不变更，迁移不替换）；
 * - 照片以内容 SHA-256 标识并保持展示顺序，本地照片 UUID 只是
 *   本机文件句柄，不进同步载荷；
 * - 标签没有独立实体，标签改/重命名/合并表现为受影响日记的载荷变更；
 * - 邮票 entityId = 日期 ISO 字符串，载荷携带邮票稳定 ID；
 * - 外观 entityId 固定为 [SyncReplica.APPEARANCE_ENTITY_ID]，可选同步。
 */

/** 日记 -> 同步载荷。[photoHashes] 须与 entry.photos 同序同长。 */
fun entryPayload(entry: Entry, photoHashes: List<String>): EntryPayload {
    require(photoHashes.size == entry.photos.size) { "照片哈希与照片列表长度不一致" }
    return EntryPayload(
        text = entry.text,
        epochMilli = entry.time,
        zoneId = entry.zone,
        photoHashes = photoHashes,
        tags = entry.tagList().distinct(),
        mood = entry.mood,
        weather = entry.weather,
        favorite = entry.favorite,
        trashed = entry.deleted
    )
}

/**
 * 同步载荷 -> 日记。[photoIds] 须与 payload.photoHashes 同序同长，
 * 由调用方按哈希解析/物化本地照片后传入。标签以空格连接（与业务
 * 存储格式一致，解析时分隔符差异不影响标签集合与顺序）。
 */
fun payloadEntry(entityId: String, payload: EntryPayload, photoIds: List<String>): Entry {
    require(photoIds.size == payload.photoHashes.size) { "照片 ID 与哈希列表长度不一致" }
    return Entry(
        id = entityId,
        time = payload.epochMilli,
        text = payload.text,
        photos = photoIds,
        tags = payload.tags.joinToString(" "),
        mood = payload.mood,
        weather = payload.weather,
        favorite = payload.favorite,
        deleted = payload.trashed,
        zone = payload.zoneId
    )
}

/** 邮票日期标记 -> 同步载荷（entityId 即日期 ISO 字符串）。 */
fun stampPayload(day: LocalDate, stampId: String): StampPayload =
    StampPayload(dateIso = day.toString(), stampId = stampId)

/** 外观显式键值 -> 同步载荷（未知键过滤，见 [Appearance.explicitValues]）。 */
fun appearancePayload(values: Map<String, String>): AppearancePayload =
    AppearancePayload(Appearance.explicitValues(values))

/**
 * 记录一次本地变更（载荷为 null 表示永久删除墓碑），无实际变化时返回
 * null 且不产生队列条目：主版本载荷与新载荷相等、或已是墓碑再删，
 * 都不重复入队。普通编辑、收藏、删除不得代替用户解决冲突。
 */
fun recordLocalChange(
    replica: SyncReplica,
    entityId: String,
    kind: EntityKind,
    payload: SyncPayload?,
    wallTimeEpochMilli: Long = System.currentTimeMillis()
): SyncChange? {
    val current = replica.record(entityId)
    if (current != null && current.kind == kind && current.payload == payload
    ) {
        return null
    }
    if (replica.conflict(entityId) != null) {
        throw SyncException.Permanent("请先在同步设置中确认该条目的冲突版本")
    }
    return if (payload == null) {
        replica.localDelete(entityId, kind, wallTimeEpochMilli)
    } else {
        replica.localUpsert(entityId, kind, payload, wallTimeEpochMilli)
    }
}

/** 首次加入同步空间时本地库的分类，决定是否需要用户确认合并。 */
enum class JoinClassification {
    /** 空白库：无日记/邮票/外观显式值，可直接加入并拉取。 */
    BLANK,

    /** 已有业务数据但从未加入过任何空间：加入即把现有数据作为基线变更上传，须用户确认。 */
    EXISTING_DATA,

    /** 本机曾加入同一空间（有设备身份与绑定）：恢复参与，不重新生成基线。 */
    RETURNING_DEVICE,

    /** 本机已绑定其他空间：拒绝加入，绝不擅自合并无关空间。 */
    WRONG_SPACE
}

/** 分类首次加入：只看绑定关系与是否有业务数据，不做任何合并推断。 */
fun classifyJoin(
    hasBusinessData: Boolean,
    boundSpaceId: String?,
    targetSpaceId: String
): JoinClassification {
    require(targetSpaceId.isNotBlank()) { "spaceId 不得为空" }
    return when {
        boundSpaceId != null && boundSpaceId != targetSpaceId -> JoinClassification.WRONG_SPACE
        boundSpaceId == targetSpaceId -> JoinClassification.RETURNING_DEVICE
        hasBusinessData -> JoinClassification.EXISTING_DATA
        else -> JoinClassification.BLANK
    }
}

/**
 * 加入空间的门禁判定：错误空间恒拒绝；已有数据加入须显式确认合并
 * （[confirmMergeExisting]），未确认抛 [SyncException.Permanent] 且
 * 调用方不得产生任何状态变更。空白库与旧参与设备直接放行。
 */
fun requireJoinAllowed(
    classification: JoinClassification,
    confirmMergeExisting: Boolean
) {
    when (classification) {
        JoinClassification.WRONG_SPACE -> throw SyncException.Permanent(
            "本机已绑定其他同步空间，拒绝合并无关空间"
        )
        JoinClassification.EXISTING_DATA -> if (!confirmMergeExisting) {
            throw SyncException.Permanent(
                "本地已有数据，加入同步空间前须确认将现有数据作为基线合并"
            )
        }
        JoinClassification.BLANK, JoinClassification.RETURNING_DEVICE -> Unit
    }
}
