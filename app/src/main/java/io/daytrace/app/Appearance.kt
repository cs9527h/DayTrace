package io.daytrace.app

/**
 * 外观设置（纯 Kotlin 模型）。事务存储（Store 的 appearance_kv 表）是事实源，
 * SharedPreferences 只保留为启动镜像与旧版迁移来源；同步载荷只携带用户
 * 显式设置过的键（见 [explicitValues]），缺失键表示用默认值。
 */
data class Appearance(
    val dark: Int, val scale: Float, val compact: Boolean,
    val calendar: Boolean, val language: String
) {
    /** 全部键的字符串编码（备份与镜像用，键名与旧版 SharedPreferences 一致）。 */
    fun values(): Map<String, String> = linkedMapOf(
        KEY_DARK to dark.toString(),
        KEY_SCALE to scale.toString(),
        KEY_COMPACT to compact.toString(),
        KEY_CALENDAR to calendar.toString(),
        KEY_LANGUAGE to language
    )

    companion object {
        const val KEY_DARK = "dark"
        const val KEY_SCALE = "scale"
        const val KEY_COMPACT = "compact"
        const val KEY_CALENDAR = "calendar"
        const val KEY_LANGUAGE = "language"

        /** 可同步/可持久化的全部外观键。 */
        val KEYS: Set<String> = setOf(KEY_DARK, KEY_SCALE, KEY_COMPACT, KEY_CALENDAR, KEY_LANGUAGE)

        val DEFAULT = Appearance(0, 1f, false, true, "zh-CN")

        /**
         * 由显式键值还原外观：未知键忽略，非法值回退默认并钳制范围，
         * 与旧版备份恢复的钳制规则一致，绝不因一条坏值丢弃整份设置。
         */
        fun fromValues(values: Map<String, String>): Appearance = Appearance(
            dark = values[KEY_DARK]?.toIntOrNull()?.coerceIn(0, 2) ?: DEFAULT.dark,
            scale = values[KEY_SCALE]?.toFloatOrNull()?.coerceIn(0.75f, 1.75f) ?: DEFAULT.scale,
            compact = values[KEY_COMPACT]?.toBooleanStrictOrNull() ?: DEFAULT.compact,
            calendar = values[KEY_CALENDAR]?.toBooleanStrictOrNull() ?: DEFAULT.calendar,
            language = values[KEY_LANGUAGE]?.takeIf { it in listOf("zh-CN", "zh-TW", "en") }
                ?: DEFAULT.language
        )

        /** 只保留已知键的显式值（同步载荷与事务存储共用同一过滤规则）。 */
        fun explicitValues(values: Map<String, String>): Map<String, String> =
            values.filterKeys { it in KEYS }.toSortedMap()
    }
}
