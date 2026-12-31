package io.daytrace.app

import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import androidx.core.content.edit
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.io.StringReader
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class Preview(
    val entries: Int, val photos: Int, val duplicates: Int, val conflicts: Int,
    val stamps: Int, val stampConflicts: Int,
    val digest: String, val hasDraft: Boolean, val emptyTarget: Boolean
)

internal fun Snapshot.compare(target: Snapshot, digest: String): Preview {
    val existing = target.entries.associateBy { it.id }
    val duplicates = entries.count { existing[it.id] == it }
    val conflicts = entries.count { it.id in existing || it.id == target.draft?.id } - duplicates
    hashes.forEach { (id, sha) ->
        require(target.hashes[id]?.let { it == sha } != false) { "Conflicting attachment" }
    }
    val stampConflicts = stamps.count { (day, id) ->
        target.stamps[day]?.let { it != id } == true
    }
    return Preview(entries.size, hashes.size, duplicates, conflicts, stamps.size,
        stampConflicts, digest, draft != null,
        target.entries.isEmpty() && target.draft == null)
}

private const val JSON_LIMIT = 16L * 1024 * 1024
private const val TOTAL_LIMIT = 2_000_000_000L
private const val PHOTO_COUNT = 20000
private fun Context.appearance() = getSharedPreferences("appearance", Context.MODE_PRIVATE)

private fun Entry.json() = JSONObject().apply {
    put("id", id)
    put("time", time)
    put("zone", zone)
    put("text", text)
    put("tags", tags)
    put("mood", mood)
    put("weather", weather)
    put("favorite", favorite)
    put("deleted", deleted)
    put("photos", JSONArray(photos))
}

private fun Snapshot.json(context: Context): ByteArray {
    val prefs = context.appearance()
    return JSONObject().apply {
        put("version", 1)
        put("entries", JSONArray().also { a -> entries.forEach { a.put(it.json()) } })
        if (draft != null) put("draft", draft.json())
        put("media", JSONObject(hashes))
        put("stamps", JSONObject(stamps))
        put("appearance", JSONObject().apply {
            put("dark", prefs.getInt("dark", 0))
            put("scale", prefs.getFloat("scale", 1f).toDouble())
            put("calendar", prefs.getBoolean("calendar", true))
            put("compact", prefs.getBoolean("compact", false))
            put("language", prefs.getString("language", "zh-CN"))
        })
    }.toString().toByteArray()
}

private fun ByteArray.digest() = MessageDigest.getInstance("SHA-256").digest(this)
    .joinToString("") { "%02x".format(it) }

private fun Store.zip(data: Snapshot, stream: OutputStream, progress: (Int) -> Unit) {
    val bytes = data.json(context)
    val rows = data.entries + listOfNotNull(data.draft)
    val nodes = 11 + rows.sumOf { 11 + it.photos.size } + data.hashes.size + data.stamps.size
    require(nodes <= 800000 && bytes.size <= JSON_LIMIT && data.hashes.size <= PHOTO_COUNT &&
        data.entries.size <= 50000 && data.stamps.size <= 50000 &&
        data.hashes.keys.sumOf { file(it).length() } + bytes.size <= TOTAL_LIMIT) {
        "Backup exceeds import limits"
    }
    ZipOutputStream(stream).use { zip ->
        zip.putNextEntry(ZipEntry("manifest.json"))
        zip.write(JSONObject().put("version", 1).put("journal.json", bytes.digest()).toString().toByteArray())
        zip.closeEntry()
        zip.putNextEntry(ZipEntry("journal.json"))
        zip.write(bytes)
        zip.closeEntry()
        data.hashes.entries.forEachIndexed { index, (id, sha) ->
            zip.putNextEntry(ZipEntry("images/$id"))
            require(file(id).inputStream().use { it.transfer(zip, PHOTO_LIMIT) } == sha) { "Damaged photo" }
            zip.closeEntry()
            progress((index + 1) * 99 / data.hashes.size)
        }
    }
}

private fun String.escape() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
private fun String.csv(): String {
    val protect = if (trimStart().firstOrNull() in listOf('=', '+', '-', '@') ||
        firstOrNull() in listOf('\t', '\r', '\n')) "'" else ""
    return "\"" + protect + replace("\"", "\"\"") + "\""
}

private fun Store.readable(data: Snapshot, stream: OutputStream, format: String, progress: (Int) -> Unit) {
    fun emit(value: String) = stream.write(value.toByteArray())
    if (format == "html") {
        emit("""<!doctype html><meta charset="utf-8"><meta name="viewport" content="width=device-width">
            <meta http-equiv="Content-Security-Policy" content="default-src 'none';img-src data:;style-src 'unsafe-inline'">
            <title>DayTrace</title><style>body{max-width:42rem;margin:auto;padding:1rem;font:17px/1.7 sans-serif}
            img{max-width:100%}pre{font:inherit;white-space:pre-wrap;overflow-wrap:anywhere}</style>""")
    }
    if (format == "csv") emit("id,time,zone,text,tags,mood,weather,favorite,photos\r\n")
    data.entries.forEachIndexed { index, entry ->
        val date = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(
            Instant.ofEpochMilli(entry.time).atZone(ZoneId.of(entry.zone)))
        val meta = listOf(if (entry.favorite) "★" else "", entry.mood, entry.weather, entry.tags)
            .filter { it.isNotBlank() }.joinToString(" · ").escape()
        when (format) {
            "csv" -> emit(listOf(entry.id, date, entry.zone, entry.text, entry.tags,
                entry.mood, entry.weather, entry.favorite.toString(), entry.photos.joinToString(" "))
                .joinToString(",") { it.csv() } + "\r\n")
            "html" -> emit("<h2>$date</h2><small>$meta</small><pre>${entry.text.escape()}</pre>")
            "md" -> emit("## $date\n\n<small>$meta</small>\n\n<pre>${entry.text.escape()}</pre>\n\n")
        }
        if (format != "csv") entry.photos.forEach { id ->
            val f = file(id)
            val options = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
            android.graphics.BitmapFactory.decodeFile(f.path, options)
            val mime = requireNotNull(options.outMimeType) { "Damaged photo $id" }
            emit("<img alt=\"$id\" src=\"data:$mime;base64,")
            val encoded = Base64.getEncoder().wrap(object : java.io.FilterOutputStream(stream) {
                override fun close() = flush()
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
            })
            encoded.use { require(f.inputStream().use { it.transfer(encoded, PHOTO_LIMIT) } == data.hashes[id]) }
            emit("\">\n\n")
        }
        progress((index + 1) * 99 / data.entries.size)
    }
}

suspend fun Store.export(uri: Uri, format: String = "zip", progress: (Int) -> Unit = {}) =
    withContext(Dispatchers.IO) {
        require(uri.scheme == "content" && format in listOf("zip", "json", "csv", "html", "md"))
        val data = snapshot()
        val active = data.entries.filterNot { it.deleted }
        val used = active.flatMapTo(mutableSetOf()) { it.photos }
        val activeDays = active.mapTo(mutableSetOf()) {
            Instant.ofEpochMilli(it.time).atZone(ZoneId.of(it.zone)).toLocalDate().toString()
        }
        val visible = Snapshot(active, null, data.hashes.filterKeys { it in used },
            data.stamps.filterKeys { it in activeDays })
        val update: (Int) -> Unit = { percent ->
            ensureActive()
            progress(percent)
        }
        requireNotNull(context.contentResolver.openOutputStream(uri, "wt")).buffered().use { output ->
            when (format) {
                "zip" -> zip(data, output, update)
                "json" -> output.write(visible.json(context))
                else -> readable(visible, output, format, update)
            }
        }
        progress(100)
    }

private fun strictJson(bytes: ByteArray): JSONObject {
    val source = bytes.decodeToString(throwOnInvalidSequence = true)
    // Reject invalid syntax, duplicate names and deep inputs before org.json allocates a tree.
    JsonReader(StringReader(source)).use { reader ->
        var nodes = 0
        fun visit(depth: Int) {
            require(depth <= 5 && ++nodes <= 800000) { "Excessive JSON complexity" }
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext()) visit(depth + 1)
                    reader.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    val names = mutableSetOf<String>()
                    while (reader.hasNext()) {
                        require(names.add(reader.nextName())) { "Duplicate field" }
                        visit(depth + 1)
                    }
                    reader.endObject()
                }
                JsonToken.BOOLEAN -> reader.nextBoolean()
                JsonToken.STRING, JsonToken.NUMBER -> reader.nextString()
                else -> error("Invalid JSON")
            }
        }
        visit(0)
        require(reader.peek() == JsonToken.END_DOCUMENT)
    }
    return JSONObject(source).also { require(it.get("version") == 1) { "Unknown backup version" } }
}

private fun JSONObject.entry(draft: Boolean): Entry {
    val ids = getJSONArray("photos")
    val time = get("time")
    require(time is Int || time is Long)
    return Entry(
        get("id") as String, (time as Number).toLong(), get("text") as String,
        List(ids.length()) { ids.get(it) as String }, get("tags") as String,
        get("mood") as String, get("weather") as String, get("favorite") as Boolean,
        get("deleted") as Boolean, get("zone") as String
    ).also { it.validate(draft) }
}

private fun JSONObject.parseSnapshot(): Snapshot {
    val array = getJSONArray("entries")
    require(array.length() <= 50000)
    val entries = List(array.length()) { array.getJSONObject(it).entry(false) }
    require(entries.distinctBy { it.id }.size == entries.size) { "Duplicate entry" }
    val draft = if (has("draft")) getJSONObject("draft").entry(true) else null
    val media = getJSONObject("media")
    val ids = (entries + listOfNotNull(draft)).flatMapTo(mutableSetOf()) { it.photos }
    require(ids.size <= PHOTO_COUNT && media.length() == ids.size)
    val digest = Regex("[0-9a-f]{64}")
    // Stamp marks arrived after v1 shipped: an old backup without the field
    // simply carries none (and must not clear local marks on restore).
    val stamps = if (!has("stamps")) emptyMap() else {
        val marks = optJSONObject("stamps")
        require(marks != null && marks.length() <= 50000) { "Invalid stamp marks" }
        buildMap {
            val keys = marks.keys()
            while (keys.hasNext()) {
                val day = keys.next()
                // An illegal date key or a non-Int value rejects the whole
                // backup; an in-type but out-of-range index is just skipped
                // (e.g. marks from a larger plate set).
                require(runCatching { LocalDate.parse(day) }.getOrNull()
                    ?.toString() == day) { "Invalid stamp date" }
                // New backups carry stable string IDs; old backups carry
                // legacy indices, migrated here (48..59 city plates map to
                // travel/mountain, never silently dropped). Truly
                // out-of-range indices are skipped; wrong types reject.
                when (val value = marks.get(day)) {
                    is String -> {
                        require(stampIdPattern.matches(value)) { "Invalid stamp id" }
                        put(day, value)
                    }
                    is Int -> legacyStampId(value)?.let { put(day, it) }
                    else -> error("Invalid stamp value")
                }
            }
        }.toSortedMap()
    }
    return Snapshot(entries, draft, ids.associateWith {
        (media.get(it) as String).also { sha -> require(digest.matches(sha)) }
    }, stamps)
}

private fun JSONObject.applyAppearance(context: Context) {
    context.appearance().edit {
        putInt("dark", getInt("dark").coerceIn(0, 2))
        putFloat("scale", getDouble("scale").toFloat().coerceIn(0.75f, 1.75f))
        putBoolean("calendar", getBoolean("calendar"))
        putBoolean("compact", getBoolean("compact"))
        putString("language", getString("language").takeIf { it in listOf("zh-CN", "zh-TW", "en") } ?: "zh-CN")
    }
}

private fun JSONObject.validateAppearance() {
    require(get("dark") is Int && get("scale") is Number &&
        get("calendar") is Boolean && get("compact") is Boolean &&
        (get("language") as String).matches(Regex("[a-zA-Z_-]{0,20}")))
}

// Parse in manifest order. Never extract by user-supplied names or trust ZIP header lengths.
private suspend fun Store.process(
    uri: Uri, expected: Preview?, progress: (Int) -> Unit
): Pair<Preview, Int> = withContext(Dispatchers.IO) {
    require(uri.scheme == "content")
    val work = staging(context)
    try {
        val source = File(work, "source.zip")
        val digest = requireNotNull(context.contentResolver.openInputStream(uri)).use {
            it.writeLimited(source, TOTAL_LIMIT + 64L * 1024 * 1024)
        }
        if (expected != null) require(digest == expected.digest) { "File changed after preview" }
        progress(5)
        // Exports are non-ZIP64 archives with no comment. Fail closed on truncated central directory.
        val end = java.nio.ByteBuffer.allocate(22).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        java.io.RandomAccessFile(source, "r").use {
            it.seek(source.length() - 22)
            it.readFully(end.array())
        }
        require(end.int == 0x06054b50 && end.int == 0 &&
            end.getInt(12).toLong() + end.getInt(16).toLong() + 22 == source.length() &&
            end.getShort(20).toInt() == 0) { "Truncated backup" }
        val memberCount = end.getShort(10).toInt()
        require(memberCount in 2..PHOTO_COUNT + 2 && end.getShort(8) == end.getShort(10) &&
            end.getInt(12) in memberCount * 46..memberCount * 192) { "Invalid central directory" }
        // Check both the central directory and local stream. The former must not advertise
        // different names or files to another reader after this app reports successful validation.
        val central = ZipFile(source).use { archive ->
            require(archive.size() == memberCount)
            val members = mutableMapOf<String, ZipEntry>()
            val entries = archive.entries()
            while (entries.hasMoreElements()) {
                val item = entries.nextElement()
                require(!item.isDirectory && members.put(item.name, item) == null) { "Duplicate file" }
                val cap = when (item.name) {
                    "manifest.json" -> 4096L
                    "journal.json" -> JSON_LIMIT
                    else -> PHOTO_LIMIT
                }
                require(item.size in 1..cap && item.compressedSize in 1..source.length()) {
                    "Invalid member length"
                }
            }
            require(members.values.sumOf { it.size } - members.getValue("manifest.json").size <= TOTAL_LIMIT)
            members
        }
        // ZipInputStream verifies the local CRC, but not a forged central directory.
        // Compare after EOF, when DEFLATED entries have consumed their data descriptor.
        fun checkMember(local: ZipEntry) {
            val listed = central.getValue(local.name)
            require(listed.crc == local.crc && listed.size == local.size &&
                listed.compressedSize == local.compressedSize && listed.method == local.method) {
                "Inconsistent archive member"
            }
        }
        ZipInputStream(source.inputStream().buffered()).use { zip ->
            fun readJson(name: String, limit: Long, sha: String? = null): JSONObject {
                val local = requireNotNull(zip.nextEntry)
                require(local.name == name) { "Unknown archive layout" }
                val out = java.io.ByteArrayOutputStream()
                val actual = zip.transfer(out, limit)
                checkMember(local)
                if (sha != null) require(sha == actual) { "Damaged journal" }
                return strictJson(out.toByteArray())
            }
            val manifest = readJson("manifest.json", 4096)
            val journal = readJson("journal.json", JSON_LIMIT, manifest.getString("journal.json"))
            val data = journal.parseSnapshot()
            val appearance = journal.getJSONObject("appearance").also { it.validateAppearance() }
            val preview = data.compare(snapshot(), digest)
            require(central.keys == data.hashes.keys.map { "images/$it" }.toSet() +
                setOf("manifest.json", "journal.json")) { "File list mismatch" }
            var left = TOTAL_LIMIT - central.getValue("journal.json").size
            val images = mutableMapOf<String, Prepared>()
            val seen = mutableSetOf<String>()
            repeat(data.hashes.size) { index ->
                ensureActive()
                val local = requireNotNull(zip.nextEntry)
                val name = local.name
                require(name.startsWith("images/"))
                val id = checkId(name.removePrefix("images/"))
                require(seen.add(id) && id in data.hashes) { "Unexpected file" }
                val target = File(work, id)
                require(zip.writeLimited(target, minOf(left, PHOTO_LIMIT)) == data.hashes[id]) {
                    "Damaged attachment"
                }
                checkMember(local)
                left -= target.length()
                val image = prepare(target, false)
                if (expected != null) images[id] = image else {
                    target.delete()
                    File(target.path + ".thumb").delete()
                }
                progress(5 + (index + 1) * 93 / data.hashes.size)
            }
            require(zip.nextEntry == null) { "Unexpected file" }
            ensureActive()
            val inserted = if (expected != null) {
                merge(data, images, expected).also {
                    if (expected.emptyTarget) appearance.applyAppearance(context)
                }
            } else 0
            progress(100)
            preview to inserted
        }
    } finally {
        work.deleteRecursively()
    }
}

suspend fun Store.preview(uri: Uri, progress: (Int) -> Unit = {}): Preview =
    process(uri, null, progress).first

suspend fun Store.restore(uri: Uri, preview: Preview, progress: (Int) -> Unit = {}): Int =
    process(uri, preview, progress).second
