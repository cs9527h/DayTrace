package io.daytrace.app

import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** 日记条目（纯 Kotlin 模型，JVM 测试与同步桥接共用；存储见 Store.kt）。 */
data class Entry(
    val id: String = UUID.randomUUID().toString(),
    val time: Long = System.currentTimeMillis(),
    val text: String = "",
    val photos: List<String> = emptyList(),
    val tags: String = "",
    val mood: String = "",
    val weather: String = "",
    val favorite: Boolean = false,
    val deleted: Boolean = false,
    val zone: String = ZoneId.systemDefault().id
)

internal fun checkId(id: String): String {
    require(id.length == 36 && UUID.fromString(id).toString() == id) { "Invalid identifier" }
    return id
}

internal fun Entry.validate(draft: Boolean) {
    checkId(id)
    require(draft || text.isNotBlank() || photos.isNotEmpty()) { "Empty entry" }
    require(photos.size <= 256 && photos.distinct().size == photos.size) { "Invalid photo list" }
    photos.forEach(::checkId)
    require(text.toByteArray().size <= 1048576 &&
        listOf(tags, mood, weather).all { it.toByteArray().size <= 8192 }) { "Entry too large" }
    require(Instant.ofEpochMilli(time).atZone(ZoneId.of(zone)).year in 1..9999) { "Invalid date" }
}
