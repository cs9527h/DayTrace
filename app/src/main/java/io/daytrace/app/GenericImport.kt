package io.daytrace.app

import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.Charset
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.zip.ZipFile

/**
 * 通用日记导入：Markdown（frontmatter / 纯文本 / 多篇 / ZIP 包）、
 * JSON、CSV、Day One JSON、Journey JSON，及既有 lrrj v2 备份包。
 *
 * 统一走预览计数 → 确认 → 导入前自动备份 → merge 同事务写入；
 * 条目 ID 由源 ID 或内容指纹确定性派生，重复导入幂等跳过，
 * 同 ID 内容不同计冲突并保留本地，不覆盖。
 *
 * Day One / Journey 字段映射按其公开导出结构实现，未经脱敏真实
 * 样本验证，不宣称完全兼容；未知字段不猜测、不映射。
 */
enum class ImportFormat { LRRJ, MARKDOWN, JSON, CSV, DAY_ONE, JOURNEY }

data class ImportPreview(
    val format: ImportFormat,
    val preview: Preview,
    /** 源文件中无法解析而跳过的条目数（无日期/空正文/超限/包内重复）。 */
    val skipped: Int,
    /** 源中引用但包内缺失、因而未导入的照片数。 */
    val missingPhotos: Int
)

internal data class ImportedEntry(
    val id: String,
    val time: Long,
    val zone: String,
    val text: String,
    val tags: String = "",
    val mood: String = "",
    val weather: String = "",
    val favorite: Boolean = false,
    val deleted: Boolean = false,
    /** 照片引用键（包内成员名 / 文件名 / Day One identifier），导入时解析。 */
    val photoRefs: List<String> = emptyList()
)

internal data class ParsedImport(
    val format: ImportFormat,
    val entries: List<ImportedEntry>,
    val skipped: Int
)

private const val IMPORT_ENTRY_LIMIT = 50000
private const val IMPORT_TEXT_LIMIT = 128L * 1024 * 1024
private const val IMPORT_ZIP_LIMIT = 2_000_000_000L

internal fun importUuid(format: ImportFormat, sourceKey: String): String =
    UUID.nameUUIDFromBytes("import:$format:$sourceKey".toByteArray(Charsets.UTF_8)).toString()

private fun fingerprint(vararg parts: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(parts.joinToString("\u0000").toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/** 源 ID 是合法 UUID 时直接沿用（自家 JSON/CSV、Day One 往返幂等），
 *  否则按格式+源 ID 派生；无源 ID 时用内容指纹派生。 */
private fun resolveId(format: ImportFormat, sourceId: String?, contentKey: () -> String): String {
    val raw = sourceId?.trim().orEmpty()
    if (raw.isNotEmpty()) {
        runCatching { UUID.fromString(raw) }.getOrNull()?.let { return it.toString() }
        return importUuid(format, raw)
    }
    return importUuid(format, "fp:" + contentKey())
}

private fun String.meta(): String {
    var value = trim()
    while (value.toByteArray(Charsets.UTF_8).size > 8192) value = value.dropLast(64)
    return value
}

private fun validZone(raw: String?): String? =
    raw?.trim()?.takeIf { it.isNotEmpty() }
        ?.let { runCatching { ZoneId.of(it).id }.getOrNull() }

internal data class ImportTime(val millis: Long, val zone: String)

private val localPatterns = listOf(
    "yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm",
    "yyyy/MM/dd HH:mm:ss", "yyyy/MM/dd HH:mm",
    "yyyy年M月d日 HH:mm:ss", "yyyy年M月d日 HH:mm"
).map { DateTimeFormatter.ofPattern(it) }

private val datePatterns = listOf("yyyy/MM/dd", "yyyy年M月d日")
    .map { DateTimeFormatter.ofPattern(it) }

private fun offsetZone(offset: ZoneOffset): String =
    if (offset.totalSeconds == 0) "UTC" else offset.id

/** epoch 秒/毫秒/微秒按量级识别；过小或过大视为无效。 */
internal fun epochImportTime(value: Long, zoneHint: String?): ImportTime? {
    val millis = when {
        value in 100_000_000_000L..253_402_300_799_999L -> value
        value in 100_000_000L..253_402_300_799L -> value * 1000
        value in 100_000_000_000_000L..253_402_300_799_999_999L -> value / 1000
        else -> return null
    }
    return ImportTime(millis, validZone(zoneHint) ?: ZoneId.systemDefault().id)
}

internal fun parseImportTime(raw: String?, zoneHint: String?): ImportTime? {
    val value = raw?.trim()?.trim('"')?.takeIf { it.isNotEmpty() } ?: return null
    value.toLongOrNull()?.let { return epochImportTime(it, zoneHint) }
    runCatching { OffsetDateTime.parse(value) }.getOrNull()?.let {
        return ImportTime(it.toInstant().toEpochMilli(),
            validZone(zoneHint) ?: offsetZone(it.offset))
    }
    runCatching { Instant.parse(value) }.getOrNull()?.let {
        return ImportTime(it.toEpochMilli(), validZone(zoneHint) ?: "UTC")
    }
    val zone = ZoneId.of(validZone(zoneHint) ?: ZoneId.systemDefault().id)
    runCatching { LocalDateTime.parse(value) }.getOrNull()?.let {
        return ImportTime(it.atZone(zone).toInstant().toEpochMilli(), zone.id)
    }
    for (pattern in localPatterns) {
        runCatching { LocalDateTime.parse(value, pattern) }.getOrNull()?.let {
            return ImportTime(it.atZone(zone).toInstant().toEpochMilli(), zone.id)
        }
    }
    runCatching { LocalDate.parse(value) }.getOrNull()?.let {
        return ImportTime(it.atStartOfDay(zone).toInstant().toEpochMilli(), zone.id)
    }
    for (pattern in datePatterns) {
        runCatching { LocalDate.parse(value, pattern) }.getOrNull()?.let {
            return ImportTime(it.atStartOfDay(zone).toInstant().toEpochMilli(), zone.id)
        }
    }
    return null
}

/** 组装条目并做与 Entry.validate 同口径的检查；不合格返回 null 计跳过。 */
private fun buildEntry(
    format: ImportFormat,
    sourceId: String?,
    time: ImportTime?,
    text: String,
    tags: String = "",
    mood: String = "",
    weather: String = "",
    favorite: Boolean = false,
    deleted: Boolean = false,
    photoRefs: List<String> = emptyList(),
    fingerprintTime: Boolean = true
): ImportedEntry? {
    if (time == null) return null
    val body = text.trim()
    if (body.isEmpty() && photoRefs.isEmpty()) return null
    if (body.toByteArray(Charsets.UTF_8).size > 1048576) return null
    val entry = ImportedEntry(
        id = resolveId(format, sourceId) {
            fingerprint(
                if (fingerprintTime) time.millis.toString() else "",
                time.zone, body, tags, mood, weather,
                favorite.toString(), photoRefs.joinToString(",")
            )
        },
        time = time.millis, zone = time.zone, text = body,
        tags = tags.meta(), mood = mood.meta(), weather = weather.meta(),
        favorite = favorite, deleted = deleted,
        photoRefs = photoRefs.distinct().take(256)
    )
    return entry.takeIf {
        runCatching {
            Entry(it.id, it.time, it.text.ifEmpty { "x" },
                it.photoRefs.map { ref -> importUuid(format, "ref:$ref") },
                it.tags, it.mood, it.weather, it.favorite, it.deleted, it.zone)
                .validate(false)
        }.isSuccess
    }
}

/** 包内完全重复的行计跳过，同 ID 不同内容拒绝导入；总量超限整包拒绝。 */
private fun finish(format: ImportFormat, raw: List<ImportedEntry?>, skipped: Int): ParsedImport {
    require(raw.size <= IMPORT_ENTRY_LIMIT) { "Too many entries" }
    val seen = mutableMapOf<String, ImportedEntry>()
    var extra = skipped
    val entries = raw.filterNotNull().filter {
        val prior = seen.putIfAbsent(it.id, it)
        require(prior == null || prior == it) { "Conflicting versions of one entry in import" }
        if (prior == null) true else { extra++; false }
    }
    extra += raw.count { it == null }
    require(entries.isNotEmpty()) { "No importable entries found" }
    return ParsedImport(format, entries, extra)
}

// ---------------------------------------------------------------- Markdown

private val imageEmbed = Regex("""!\[[^\]]*]\(([^)\s]+)(?:\s+"[^"]*")?\)""")

/** 解析 frontmatter 块（lines[start] 为 ---），返回字段表与正文起始行；
 *  不是合法 frontmatter（无闭合/无已知键）返回 null。 */
private fun frontmatterAt(
    lines: List<String>, start: Int
): Pair<Map<String, String>, Int>? {
    if (lines.getOrNull(start)?.trim() != "---") return null
    val end = (start + 1 until minOf(lines.size, start + 200))
        .firstOrNull { lines[it].trim() == "---" } ?: return null
    val fields = mutableMapOf<String, String>()
    var listKey: String? = null
    for (i in start + 1 until end) {
        val line = lines[i]
        val item = line.trim().removePrefix("- ").trim()
        val activeList = listKey
        if (line.trimStart().startsWith("- ") && activeList != null) {
            fields[activeList] =
                listOfNotNull(fields[activeList]?.takeIf { it.isNotEmpty() }, item)
                    .joinToString(",")
            continue
        }
        val colon = line.indexOf(':')
        if (colon <= 0) { listKey = null; continue }
        val key = line.substring(0, colon).trim().lowercase()
        if (!key.matches(Regex("[a-z0-9_-]+"))) { listKey = null; continue }
        val value = line.substring(colon + 1).trim()
            .removeSurrounding("[", "]").trim().trim('"', '\'')
        fields[key] = value
        listKey = if (value.isEmpty()) key else null
    }
    val known = setOf("id", "date", "time", "created", "created_at", "datetime",
        "title", "tags", "mood", "weather", "favorite", "starred", "zone", "timezone")
    if (fields.keys.none { it in known }) return null
    return fields to end + 1
}

private fun splitList(raw: String?): List<String> =
    raw?.split(',', '，', ';', '；')?.map { it.trim().trim('"', '\'', '#') }
        ?.filter { it.isNotEmpty() } ?: emptyList()

private fun truthy(raw: String?): Boolean =
    raw?.trim()?.lowercase() in setOf("true", "1", "yes", "y", "★", "是")

private fun markdownEntry(
    fields: Map<String, String>,
    bodyRaw: String,
    fileName: String?,
    fallbackTime: Long,
    fallbackZone: String?,
    resolvePhotos: Boolean,
    baseDir: String
): ImportedEntry? {
    var body = bodyRaw.trim()
    val refs = mutableListOf<String>()
    splitList(fields["images"]).forEach { refs += it }
    if (resolvePhotos) {
        imageEmbed.findAll(body).forEach { match ->
            val ref = match.groupValues[1].trim('<', '>')
            if (!ref.startsWith("http") && !ref.startsWith("data:")) refs += ref
        }
        body = imageEmbed.replace(body) { match ->
            val ref = match.groupValues[1].trim('<', '>')
            if (ref.startsWith("http") || ref.startsWith("data:")) match.value else ""
        }.replace(Regex("\n{3,}"), "\n\n").trim()
    }
    val title = fields["title"]?.trim().orEmpty()
    if (title.isNotEmpty() && !body.startsWith(title) && !body.startsWith("# $title")) {
        body = if (body.isEmpty()) title else "$title\n\n$body"
    }
    val zoneHint = fields["zone"] ?: fields["timezone"] ?: fallbackZone
    val dated = parseImportTime(
        fields["date"] ?: fields["time"] ?: fields["created"]
            ?: fields["created_at"] ?: fields["datetime"], zoneHint
    ) ?: fileNameDate(fileName, zoneHint)
    val time = dated ?: ImportTime(fallbackTime,
        validZone(zoneHint) ?: ZoneId.systemDefault().id)
    val normalizedRefs = refs.map { normalizeRef(baseDir, it) }
        .filter { it.isNotEmpty() }
    return buildEntry(
        ImportFormat.MARKDOWN, fields["id"], time, body,
        tags = splitList(fields["tags"]).joinToString(", "),
        mood = fields["mood"].orEmpty(),
        weather = fields["weather"].orEmpty(),
        favorite = truthy(fields["favorite"]) || truthy(fields["starred"]),
        deleted = truthy(fields["deleted"]),
        photoRefs = if (resolvePhotos) normalizedRefs else emptyList(),
        // 无日期纯文本用文件时间兜底，指纹不含时间以保证重复导入幂等。
        fingerprintTime = dated != null
    )
}

private val fileNameDatePattern =
    Regex("""(20\d{2})[-_.](0[1-9]|1[0-2])[-_.](0[1-9]|[12]\d|3[01])""")

private fun fileNameDate(fileName: String?, zoneHint: String?): ImportTime? {
    val match = fileName?.let { fileNameDatePattern.find(it) } ?: return null
    return parseImportTime(
        "${match.groupValues[1]}-${match.groupValues[2]}-${match.groupValues[3]}", zoneHint)
}

/** 把相对引用归一到包内路径；越界（.. 逃出根）返回空串丢弃。 */
internal fun normalizeRef(baseDir: String, ref: String): String {
    val decoded = runCatching {
        java.net.URLDecoder.decode(ref, Charsets.UTF_8.name())
    }.getOrDefault(ref)
    val parts = mutableListOf<String>()
    val joined = if (decoded.startsWith("/")) decoded else
        listOf(baseDir, decoded).filter { it.isNotEmpty() }.joinToString("/")
    for (part in joined.split('/')) {
        when (part) {
            "", "." -> Unit
            ".." -> if (parts.isEmpty()) return "" else parts.removeAt(parts.lastIndex)
            else -> parts += part
        }
    }
    return parts.joinToString("/")
}

/** 拾光日记自家 Markdown 阅读副本：## ISO 时间 + <small>元信息</small> + <pre>正文</pre>。
 *  照片为内嵌 data URI，不在此恢复（完整恢复走 ZIP 备份）。 */
private fun parseExportMarkdown(text: String): ParsedImport? {
    val blocks = text.split(Regex("(?m)^## "))
    if (blocks.size < 2) return null
    val entries = mutableListOf<ImportedEntry?>()
    var matched = 0
    for (block in blocks.drop(1)) {
        val heading = block.lineSequence().firstOrNull()?.trim().orEmpty()
        val time = parseImportTime(heading, null)
        val pre = Regex("(?s)<pre>(.*?)</pre>").find(block)?.groupValues?.get(1)
        if (time == null || pre == null) { entries += null; continue }
        matched++
        val meta = Regex("(?s)<small>(.*?)</small>").find(block)?.groupValues?.get(1)
            ?.let { unescapeHtml(it) }.orEmpty()
        val parts = meta.split(" · ").map { it.trim() }.filter { it.isNotEmpty() }
        entries += buildEntry(
            ImportFormat.MARKDOWN, null, time, unescapeHtml(pre),
            tags = parts.filter { it != "★" }.joinToString(", "),
            favorite = "★" in parts
        )
    }
    if (matched == 0) return null
    return finish(ImportFormat.MARKDOWN, entries, 0)
}

internal fun unescapeHtml(raw: String): String = raw
    .replace("&lt;", "<").replace("&gt;", ">")
    .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
    .replace("&nbsp;", " ").replace("&amp;", "&")

internal fun parseMarkdownImport(
    text: String,
    fileName: String? = null,
    fallbackTime: Long = System.currentTimeMillis(),
    fallbackZone: String? = null,
    resolvePhotos: Boolean = false,
    baseDir: String = ""
): ParsedImport {
    val clean = text.removePrefix("\uFEFF").replace("\r\n", "\n")
    parseExportMarkdown(clean)?.let { return it }
    val lines = clean.split("\n")
    val segments = mutableListOf<Pair<Map<String, String>, String>>()
    var i = 0
    var plain = StringBuilder()
    fun flushPlain() {
        if (plain.toString().isNotBlank()) {
            segments += emptyMap<String, String>() to plain.toString()
        }
        plain = StringBuilder()
    }
    while (i < lines.size) {
        val front = frontmatterAt(lines, i)
        if (front != null) {
            flushPlain()
            val (fields, bodyStart) = front
            var j = bodyStart
            while (j < lines.size && frontmatterAt(lines, j) == null) j++
            segments += fields to lines.subList(bodyStart, j).joinToString("\n")
            i = j
        } else {
            plain.append(lines[i]).append('\n')
            i++
        }
    }
    flushPlain()
    require(segments.isNotEmpty()) { "Empty markdown" }
    val entries = segments.map { (fields, body) ->
        markdownEntry(fields, body, fileName, fallbackTime, fallbackZone,
            resolvePhotos, baseDir)
    }
    return finish(ImportFormat.MARKDOWN, entries, 0)
}

// -------------------------------------------------------------------- JSON

private fun JSONObject.stringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else when (val value = get(key)) {
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> null
    }

private fun JSONObject.firstString(vararg keys: String): String? =
    keys.firstNotNullOfOrNull { stringOrNull(it)?.takeIf { v -> v.isNotBlank() } }

private fun JSONObject.boolOf(vararg keys: String): Boolean =
    keys.any { key ->
        when (val value = if (has(key) && !isNull(key)) get(key) else null) {
            is Boolean -> value
            is Number -> value.toInt() != 0
            is String -> truthy(value)
            else -> false
        }
    }

private fun JSONObject.tagsOf(): String = when (val value =
    if (has("tags") && !isNull("tags")) get("tags") else null) {
    is JSONArray -> (0 until value.length())
        .mapNotNull { value.optString(it).takeIf { tag -> tag.isNotBlank() } }
        .joinToString(", ")
    is String -> splitList(value).joinToString(", ")
    else -> ""
}

private fun JSONObject.weatherOf(): String = when (val value =
    if (has("weather") && !isNull("weather")) get("weather") else null) {
    is String -> value
    is JSONObject -> value.firstString(
        "conditionsDescription", "description", "condition", "text").orEmpty()
    else -> ""
}

private fun jsonTime(obj: JSONObject, zoneHint: String?, vararg keys: String): ImportTime? {
    for (key in keys) {
        if (!obj.has(key) || obj.isNull(key)) continue
        when (val value = obj.get(key)) {
            is Number -> epochImportTime(value.toLong(), zoneHint)?.let { return it }
            is String -> parseImportTime(value, zoneHint)?.let { return it }
        }
    }
    return null
}

private fun genericJsonEntry(obj: JSONObject, fallbackZone: String?): ImportedEntry? {
    val zoneHint = obj.firstString("zone", "timezone", "timeZone") ?: fallbackZone
    return buildEntry(
        ImportFormat.JSON,
        obj.firstString("id", "uuid", "_id"),
        jsonTime(obj, zoneHint, "time", "date", "datetime", "created",
            "created_at", "createdAt", "timestamp", "creationDate"),
        obj.firstString("text", "content", "body", "note", "entry").orEmpty(),
        tags = obj.tagsOf(),
        mood = obj.stringOrNull("mood").orEmpty(),
        weather = obj.weatherOf(),
        favorite = obj.boolOf("favorite", "favourite", "starred", "isFavorite"),
        deleted = obj.boolOf("deleted", "isDeleted", "trashed")
    )
}

private val dayOneMoment = Regex("""!\[[^\]]*]\(dayone-moment://[^)]+\)""")

private fun dayOneEntry(obj: JSONObject, fallbackZone: String?): ImportedEntry? {
    val zoneHint = obj.firstString("timeZone", "timezone") ?: fallbackZone
    val text = obj.stringOrNull("text").orEmpty()
        .replace(dayOneMoment, "")
        .replace(Regex("\n{3,}"), "\n\n")
    val photos = obj.optJSONArray("photos")?.let { array ->
        (0 until array.length()).mapNotNull { index ->
            array.optJSONObject(index)?.stringOrNull("identifier")
        }
    } ?: emptyList()
    return buildEntry(
        ImportFormat.DAY_ONE,
        obj.firstString("uuid", "id"),
        jsonTime(obj, zoneHint, "creationDate", "created", "date"),
        text,
        tags = obj.tagsOf(),
        weather = obj.weatherOf(),
        favorite = obj.boolOf("starred", "favorite"),
        photoRefs = photos
    )
}

private fun stripHtml(raw: String): String {
    if (!raw.contains('<')) return raw
    val withBreaks = raw
        .replace(Regex("(?i)<br\\s*/?>"), "\n")
        .replace(Regex("(?i)</(p|div|li|h[1-6])>"), "\n\n")
        .replace(Regex("(?i)<li[^>]*>"), "- ")
    return unescapeHtml(withBreaks.replace(Regex("<[^>]+>"), ""))
        .replace(Regex("[ \t]+\n"), "\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}

private fun journeyEntry(obj: JSONObject, fallbackZone: String?): ImportedEntry? {
    val zoneHint = obj.firstString("timezone", "timeZone") ?: fallbackZone
    val photos = obj.optJSONArray("photos")?.let { array ->
        (0 until array.length()).mapNotNull { index ->
            array.optString(index).takeIf { it.isNotBlank() }
                ?.substringAfterLast('/')
        }
    } ?: emptyList()
    return buildEntry(
        ImportFormat.JOURNEY,
        obj.firstString("id", "uuid"),
        jsonTime(obj, zoneHint, "date_journal", "date", "created", "timestamp"),
        stripHtml(obj.firstString("text", "preview_text", "content").orEmpty()),
        tags = obj.tagsOf(),
        // Journey 的 mood 可能是数字编码，映射未知时不猜测。
        mood = obj.stringOrNull("mood")?.takeIf { it.toDoubleOrNull() == null }.orEmpty(),
        weather = obj.weatherOf(),
        favorite = obj.boolOf("favourite", "favorite", "starred"),
        photoRefs = photos
    )
}

internal fun parseJsonImport(text: String, fallbackZone: String? = null): ParsedImport {
    val clean = text.removePrefix("\uFEFF").trim()
    require(clean.isNotEmpty()) { "Empty JSON" }
    val array: JSONArray
    var rootObject: JSONObject? = null
    if (clean.startsWith("[")) {
        array = JSONArray(clean)
    } else {
        val root = JSONObject(clean)
        rootObject = root
        val key = listOf("entries", "diaries", "records", "items", "data")
            .firstOrNull { root.optJSONArray(it) != null }
        array = if (key != null) root.getJSONArray(key)
            else JSONArray().put(root)
    }
    require(array.length() in 1..IMPORT_ENTRY_LIMIT) { "No importable entries found" }
    val objects = (0 until array.length()).map { array.optJSONObject(it) }
    val first = objects.firstNotNullOfOrNull { it }
        ?: error("No importable entries found")
    val root = rootObject
    val format = when {
        root != null && root.has("metadata") && root.has("entries") ->
            ImportFormat.DAY_ONE
        first.has("creationDate") && (first.has("uuid") || first.has("photos")) ->
            ImportFormat.DAY_ONE
        objects.any { it?.has("date_journal") == true } -> ImportFormat.JOURNEY
        first.has("preview_text") && (first.has("mood") || first.has("weather")) ->
            ImportFormat.JOURNEY
        else -> ImportFormat.JSON
    }
    val entries = objects.map { obj ->
        obj?.let {
            when (format) {
                ImportFormat.DAY_ONE -> dayOneEntry(it, fallbackZone)
                ImportFormat.JOURNEY -> journeyEntry(it, fallbackZone)
                else -> genericJsonEntry(it, fallbackZone)
            }
        }
    }
    return finish(format, entries, 0)
}

// --------------------------------------------------------------------- CSV

/** RFC 4180 解析：引号内逗号/换行/双引号转义。 */
internal fun parseCsvRows(text: String, delimiter: Char): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false
    var i = 0
    fun endCell() { row += cell.toString(); cell.clear() }
    fun endRow() { endCell(); rows += row; row = mutableListOf() }
    while (i < text.length) {
        val c = text[i]
        when {
            quoted && c == '"' && text.getOrNull(i + 1) == '"' -> {
                cell.append('"'); i += 2
            }
            c == '"' && (quoted || cell.isEmpty()) -> { quoted = !quoted; i++ }
            !quoted && c == delimiter -> { endCell(); i++ }
            !quoted && (c == '\n' || c == '\r') -> {
                if (c == '\r' && text.getOrNull(i + 1) == '\n') i++
                endRow(); i++
            }
            else -> { cell.append(c); i++ }
        }
    }
    if (cell.isNotEmpty() || row.isNotEmpty()) endRow()
    return rows
}

internal fun parseCsvImport(text: String, fallbackZone: String? = null): ParsedImport {
    val clean = text.removePrefix("\uFEFF")
    val headerLine = clean.lineSequence().firstOrNull { it.isNotBlank() }
        ?: error("Empty CSV")
    val delimiter = listOf(',', ';', '\t')
        .maxByOrNull { headerLine.count { c -> c == it } }
        ?.takeIf { headerLine.count { c -> c == it } > 0 }
        ?: error("Not a CSV diary export")
    val rows = parseCsvRows(clean, delimiter)
        .filter { row -> row.any { it.isNotBlank() } }
    require(rows.size >= 2) { "No importable entries found" }
    val header = rows.first().map { it.trim().lowercase() }
    fun column(vararg names: String): Int =
        names.firstNotNullOfOrNull { name ->
            header.indexOf(name).takeIf { it >= 0 }
        } ?: -1
    val textCol = column("text", "content", "body", "note", "entry", "正文", "内容")
    val timeCol = column("time", "date", "datetime", "created", "created_at",
        "timestamp", "日期", "时间")
    require(textCol >= 0 && timeCol >= 0) { "CSV needs date and text columns" }
    val idCol = column("id", "uuid")
    val zoneCol = column("zone", "timezone", "time_zone")
    val tagsCol = column("tags", "tag", "标签")
    val moodCol = column("mood", "心情")
    val weatherCol = column("weather", "天气")
    val favoriteCol = column("favorite", "favourite", "starred", "收藏")
    val deletedCol = column("deleted", "is_deleted", "已删除")
    fun cell(row: List<String>, col: Int): String =
        if (col < 0) "" else row.getOrElse(col) { "" }.let { value ->
            // 还原自家 CSV 导出的公式注入防护前缀。
            if (value.length > 1 && value[0] == '\'' &&
                value[1] in listOf('=', '+', '-', '@', '\t', '\r', '\n')
            ) value.drop(1) else value
        }
    val entries = rows.drop(1).map { row ->
        val zoneHint = cell(row, zoneCol).takeIf { it.isNotBlank() } ?: fallbackZone
        buildEntry(
            ImportFormat.CSV,
            cell(row, idCol).takeIf { it.isNotBlank() },
            parseImportTime(cell(row, timeCol), zoneHint),
            cell(row, textCol),
            tags = splitList(cell(row, tagsCol)).joinToString(", "),
            mood = cell(row, moodCol),
            weather = cell(row, weatherCol),
            favorite = truthy(cell(row, favoriteCol)),
            deleted = truthy(cell(row, deletedCol))
        )
    }
    return finish(ImportFormat.CSV, entries, 0)
}

// ------------------------------------------------------------- Store 入口

/** 导入前自动备份当前库到应用私有目录；只保留最近 5 份自动备份，
 *  备份失败抛错中止导入。 */
internal suspend fun Store.writePreImportBackup(tag: String) {
    val dir = File(context.filesDir, "pre-import-backups").apply { mkdirs() }
    val pending = File.createTempFile("pending-", ".part", dir)
    try {
        pending.outputStream().buffered().use { zip(snapshot(), it) {} }
        java.io.RandomAccessFile(pending, "rw").use { it.fd.sync() }
        val backup = File(dir, "pre-$tag-${System.currentTimeMillis()}-${pending.nameWithoutExtension}.zip")
        check(pending.renameTo(backup)) { "Backup could not be committed" }
    } finally { pending.delete() }
    dir.listFiles { file -> file.name.startsWith("pre-") && file.name.endsWith(".zip") }
        ?.sortedByDescending { it.lastModified() }
        ?.drop(5)?.forEach { it.delete() }
}

private fun decodeText(bytes: ByteArray): String =
    runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }
        .getOrElse { String(bytes, Charset.forName("GB18030")) }

private fun Store.sourceMeta(uri: Uri): Pair<String?, Long?> {
    var name: String? = null
    var modified: Long? = null
    runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) name = cursor.getString(nameIndex)
                val modifiedIndex =
                    cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                if (modifiedIndex >= 0 && !cursor.isNull(modifiedIndex)) {
                    modified = cursor.getLong(modifiedIndex).takeIf { it > 0 }
                }
            }
        }
    }
    return name to modified
}

private suspend fun Store.processDiaryImport(
    uri: Uri, expected: ImportPreview?, progress: (Int) -> Unit
): Pair<ImportPreview, Int> = withContext(Dispatchers.IO) {
    require(uri.scheme == "content")
    val work = staging(context)
    try {
        val source = File(work, "source")
        val digest = requireNotNull(context.contentResolver.openInputStream(uri)).use {
            it.writeLimited(source, IMPORT_ZIP_LIMIT)
        }
        if (expected != null) {
            require(digest == expected.preview.digest) { "File changed after preview" }
        }
        progress(5)
        val magic = source.inputStream().use { stream ->
            val buffer = ByteArray(4)
            val read = stream.read(buffer)
            if (read <= 0) ByteArray(0) else buffer.copyOf(read)
        }
        val isZip = magic.size == 4 && magic[0] == 'P'.code.toByte() &&
            magic[1] == 'K'.code.toByte()
        if (isZip) {
            processZipImport(source, digest, expected, work, progress)
        } else {
            require(source.length() <= IMPORT_TEXT_LIMIT) { "File too large" }
            val (name, modified) = sourceMeta(uri)
            val text = decodeText(source.readBytes())
            val trimmed = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
            val parsed = when {
                trimmed.startsWith("{") || trimmed.startsWith("[") ->
                    parseJsonImport(text)
                name?.lowercase()?.endsWith(".csv") == true ->
                    parseCsvImport(text)
                name?.lowercase()?.let {
                    it.endsWith(".md") || it.endsWith(".markdown") || it.endsWith(".txt")
                } == true -> parseMarkdownImport(
                    text, name, modified ?: System.currentTimeMillis())
                else -> runCatching { parseCsvImport(text) }
                    .getOrElse {
                        parseMarkdownImport(
                            text, name, modified ?: System.currentTimeMillis())
                    }
            }
            // 单文件无照片本体：引用计缺失，正文照常导入。
            val missing = parsed.entries.sumOf { it.photoRefs.size }
            require(expected == null || missing == expected.missingPhotos) { "Photo references changed" }
            val stripped = parsed.copy(
                entries = parsed.entries.map { it.copy(photoRefs = emptyList()) })
            val (preview, inserted) =
                finishImport(stripped, emptyMap(), digest, expected, progress)
            preview.copy(missingPhotos = missing) to inserted
        }
    } finally {
        work.deleteRecursively()
    }
}

private suspend fun Store.processZipImport(
    source: File,
    digest: String,
    expected: ImportPreview?,
    work: File,
    progress: (Int) -> Unit
): Pair<ImportPreview, Int> {
    return ZipFile(source).use { zip ->
        val members = zip.entries().toList().filter { !it.isDirectory }
        val names = members.map { it.name }
        require(names.distinct().size == names.size) { "Duplicate file" }
        require(names.none {
            it.startsWith("/") || it.split('/').contains("..")
        }) { "Invalid archive layout" }
        val byName = members.associateBy { it.name }
        // 既有格式优先：lrrj 走原导入器；自家备份提示走备份合并。
        byName["manifest.json"]?.let { manifestEntry ->
            val manifest = runCatching {
                JSONObject(zip.getInputStream(manifestEntry).readBytes().decodeToString())
            }.getOrNull()
            if (manifest?.optString("format") == "lrrj") {
                val (preview, inserted) = processLrrjZip(
                    source, digest, expected?.preview, work, progress)
                return ImportPreview(ImportFormat.LRRJ, preview, 0, 0) to inserted
            }
            if (byName.containsKey("journal.json")) {
                error("DayTrace backup: use backup merge instead")
            }
        }
        val markdown = members.filter {
            it.name.lowercase().let { name ->
                name.endsWith(".md") || name.endsWith(".markdown")
            }
        }
        val parsed: ParsedImport
        if (markdown.isNotEmpty()) {
            require(markdown.size <= IMPORT_ENTRY_LIMIT) { "Too many entries" }
            val all = mutableListOf<ImportedEntry>()
            var skipped = 0
            for (member in markdown) {
                require(member.size in 1..IMPORT_TEXT_LIMIT) { "Entry too large" }
                val text = decodeText(zip.getInputStream(member).readBytes())
                val baseDir = member.name.substringBeforeLast('/', "")
                val one = runCatching {
                    parseMarkdownImport(
                        text, member.name.substringAfterLast('/'),
                        member.time.takeIf { it > 0 } ?: System.currentTimeMillis(),
                        resolvePhotos = true, baseDir = baseDir)
                }.getOrNull()
                if (one == null) skipped++ else {
                    all += one.entries
                    skipped += one.skipped
                }
            }
            parsed = finish(ImportFormat.MARKDOWN, all, skipped)
        } else {
            val json = members.filter { it.name.lowercase().endsWith(".json") }
            val csv = members.filter { it.name.lowercase().endsWith(".csv") }
            val member = when {
                json.size == 1 -> json.single()
                csv.size == 1 && json.isEmpty() -> csv.single()
                else -> error("No importable diary file in archive")
            }
            require(member.size in 1..IMPORT_TEXT_LIMIT) { "File too large" }
            val text = decodeText(zip.getInputStream(member).readBytes())
            parsed = if (member.name.lowercase().endsWith(".json")) {
                parseJsonImport(text)
            } else parseCsvImport(text)
        }
        // 解析照片引用：精确成员名 → 同名文件 → Day One identifier 前缀。
        val byBasename = names.groupBy { it.substringAfterLast('/') }
        fun resolve(ref: String): String? {
            if (ref in byName) return ref
            val base = ref.substringAfterLast('/')
            byBasename[base]?.singleOrNull()?.let { return it }
            return names.singleOrNull {
                it.substringAfterLast('/').startsWith("$base.")
            }
        }
        val refs = parsed.entries.flatMap { it.photoRefs }.distinct()
        val resolved = refs.mapNotNull { ref -> resolve(ref)?.let { ref to it } }.toMap()
        val missing = refs.size - resolved.size
        require(expected == null || missing == expected.missingPhotos) { "Photo references changed" }
        val hashes = mutableMapOf<String, String>()
        val prepared = mutableMapOf<String, Prepared>()
        val photoIds = mutableMapOf<String, String>()
        resolved.entries.forEachIndexed { index, (ref, memberName) ->
            currentCoroutineContext().ensureActive()
            val target = File(work, "photo-$index")
            val sha = zip.getInputStream(byName.getValue(memberName)).use {
                it.writeLimited(target, PHOTO_LIMIT)
            }
            val photoId = importUuid(parsed.format, "photo-sha:$sha")
            if (photoId !in hashes) {
                val image = prepare(target, false)
                hashes[photoId] = sha
                if (expected != null) prepared[photoId] = image else {
                    target.delete()
                    File(target.path + ".thumb").delete()
                }
            } else {
                target.delete()
            }
            photoIds[ref] = photoId
            progress(5 + (index + 1) * 85 / maxOf(1, resolved.size))
        }
        var skipped = parsed.skipped
        val entries = parsed.entries.mapNotNull { entry ->
            val photos = entry.photoRefs.mapNotNull { photoIds[it] }.distinct()
            if (entry.text.isBlank() && photos.isEmpty()) {
                skipped++
                null
            } else entry.copy(photoRefs = photos)
        }
        require(entries.isNotEmpty()) { "No importable entries found" }
        val (preview, inserted) = finishImport(
            ParsedImport(parsed.format, entries, skipped),
            hashes, digest, expected, progress, prepared)
        return preview.copy(missingPhotos = missing) to inserted
    }
}

/** entries 的 photoRefs 在此阶段已是最终照片 ID（无照片格式为空）。 */
private suspend fun Store.finishImport(
    parsed: ParsedImport,
    hashes: Map<String, String>,
    digest: String,
    expected: ImportPreview?,
    progress: (Int) -> Unit,
    prepared: Map<String, Prepared> = emptyMap()
): Pair<ImportPreview, Int> {
    var skipped = parsed.skipped
    val entries = parsed.entries.mapNotNull { entry ->
        if (entry.text.isBlank() && entry.photoRefs.isEmpty()) {
            skipped++
            null
        } else {
            Entry(
                entry.id, entry.time, entry.text, entry.photoRefs,
                entry.tags, entry.mood, entry.weather,
                entry.favorite, entry.deleted, entry.zone
            ).also { it.validate(false) }
        }
    }
    require(entries.isNotEmpty()) { "No importable entries found" }
    val data = Snapshot(entries, null, hashes)
    val preview = data.compare(snapshot(), digest)
    val result = ImportPreview(parsed.format, preview, skipped, 0)
    if (expected != null) {
        require(result.format == expected.format &&
            result.skipped == expected.skipped) { "File changed after preview" }
    }
    currentCoroutineContext().ensureActive()
    val inserted = if (expected != null) {
        writePreImportBackup(parsed.format.name.lowercase())
        merge(data, prepared, expected.preview)
    } else 0
    progress(100)
    return result to inserted
}

suspend fun Store.previewDiaryImport(
    uri: Uri, progress: (Int) -> Unit = {}
): ImportPreview = processDiaryImport(uri, null, progress).first

suspend fun Store.importDiary(
    uri: Uri, preview: ImportPreview, progress: (Int) -> Unit = {}
): Int = processDiaryImport(uri, preview, progress).second
