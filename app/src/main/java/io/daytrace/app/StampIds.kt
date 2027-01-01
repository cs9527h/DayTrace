package io.daytrace.app

/** 邮票稳定 ID 与旧下标迁移（纯 Kotlin，JVM 测试与同步桥接共用）。 */
/** Stable stamp IDs: persisted in preferences and backups, never reorder or reuse.
 * Display order may change; these strings are the identity. */
internal val stampIds = listOf(
    "study", "exam", "fitness", "gaming", "reading", "coding",
    "cooking", "coffee", "shopping", "movie", "music", "sleep",
    "running", "cycling", "cat", "dog", "plants", "birthday",
    "dinner", "tea", "hotpot", "overtime", "diary", "travel",
    "sunny", "rain", "snow", "cloudy", "sakura", "autumn",
    "beach", "mountain", "sunset", "stars", "rainbow", "camp",
    "happy", "calm", "tired", "sad", "excited", "focus",
    "relax", "lucky", "idea", "love", "bad-day", "hope"
)
internal val stampIdPattern = Regex("[a-z0-9][a-z0-9-]{0,63}")

/** Legacy index -> stable ID. 0..47 keep their current plate; 48..59 were the
 * retired 60-plate city stamps (Beijing..London, Mt. Fuji) and map to the
 * closest surviving plate instead of being silently dropped. */
internal fun legacyStampId(index: Int): String? = when (index) {
    in stampIds.indices -> stampIds[index]
    in 48..58 -> "travel"
    59 -> "mountain"
    else -> null
}
internal fun stampIndex(id: String): Int = stampIds.indexOf(id)

/** Unknown numeric plates have no local artwork. Preserve their source identity across backup and sync. */
internal fun importedStampId(index: Int): String =
    legacyStampId(index) ?: "legacy-index-$index"
