package io.daytrace.app

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID
import java.util.zip.ZipFile

/**
 * 旅人日记备份包（lrrj v2）导入：manifest.json + diaries 目录下 .md
 * （frontmatter 仅 id/date/images）+ images/。
 * 该格式无邮票/心情/天气/标签字段，如实不映射、不猜测。
 * 条目与照片 ID 由源 ID 确定性派生，重复导入幂等（重复跳过）。
 */
internal fun lrrjUuid(kind: String, sourceId: String): String =
    UUID.nameUUIDFromBytes("lrrj:$kind:$sourceId".toByteArray(Charsets.UTF_8)).toString()

internal data class LrrjEntry(val sourceId: String, val date: String,
    val images: List<String>, val body: String)

internal fun parseLrrjMarkdown(text: String): LrrjEntry {
    val lines = text.split("\n")
    require(lines.firstOrNull()?.trim() == "---") { "Missing frontmatter" }
    val end = lines.drop(1).indexOfFirst { it.trim() == "---" }
    require(end >= 0) { "Unclosed frontmatter" }
    val fields = lines.subList(1, end + 1).mapNotNull { line ->
        val i = line.indexOf(':')
        if (i <= 0) null else line.substring(0, i).trim() to
            line.substring(i + 1).trim().trim('"')
    }.toMap()
    val id = requireNotNull(fields["id"]) { "Missing id" }
    require(id.isNotBlank() && id.length <= 128) { "Invalid id" }
    val date = requireNotNull(fields["date"]) { "Missing date" }
    OffsetDateTime.parse(date) // 校验 ISO 带时区
    val images = fields["images"]?.let { raw ->
        Regex("\"([^\"]+)\"").findAll(raw).map { it.groupValues[1] }.toList()
    } ?: emptyList()
    images.forEach {
        require(it.startsWith("../images/") &&
            !it.removePrefix("../images/").contains("..") &&
            it.substringAfterLast('/').isNotBlank()) { "Invalid image reference" }
    }
    require(images.distinct().size == images.size && images.size <= 256) { "Invalid images" }
    val body = lines.drop(end + 2).joinToString("\n").trim()
    require(body.isNotBlank() || images.isNotEmpty()) { "Empty entry" }
    return LrrjEntry(id, date, images, body)
}

private suspend fun Store.processLrrj(
    uri: Uri, expected: Preview?, progress: (Int) -> Unit
): Pair<Preview, Int> = withContext(Dispatchers.IO) {
    require(uri.scheme == "content")
    val work = staging(context)
    try {
        val source = File(work, "source.zip")
        val digest = requireNotNull(context.contentResolver.openInputStream(uri)).use {
            it.writeLimited(source, 2_000_000_000L)
        }
        if (expected != null) require(digest == expected.digest) { "File changed after preview" }
        progress(5)
        ZipFile(source).use { zip ->
            val names = zip.entries().toList().map { it.name }
            require(names.distinct().size == names.size) { "Duplicate file" }
            require(names.all { it == "manifest.json" ||
                (it.startsWith("diaries/") && it.endsWith(".md")) ||
                it.startsWith("images/") }) { "Unknown archive layout" }
            val manifest = JSONObject(zip.getInputStream(zip.getEntry("manifest.json"))
                .readBytes().decodeToString())
            require(manifest.optString("format") == "lrrj" &&
                manifest.optInt("version") == 2) { "Not an lrrj v2 backup" }
            val mdNames = names.filter { it.endsWith(".md") }
            require(mdNames.size in 1..50000 &&
                manifest.optInt("count", mdNames.size) == mdNames.size) { "Count mismatch" }
            val parsed = mdNames.map { name ->
                val entry = zip.getEntry(name)
                require(entry.size in 1..2_000_000) { "Entry too large" }
                parseLrrjMarkdown(zip.getInputStream(entry).readBytes()
                    .decodeToString(throwOnInvalidSequence = true))
            }
            require(parsed.distinctBy { it.sourceId }.size == parsed.size) { "Duplicate entry" }
            val refs = parsed.flatMap { it.images }
                .map { "images/" + it.substringAfterLast('/') }
            require(refs.distinct().size == refs.size) { "Duplicate image reference" }
            require(names.filter { it.startsWith("images/") }.toSet() == refs.toSet()) {
                "Image list mismatch"
            }
            // 图片完整性：逐张落盘校验可解码并计算哈希，损坏整包拒绝。
            val hashes = mutableMapOf<String, String>()
            val prepared = mutableMapOf<String, Prepared>()
            refs.forEachIndexed { index, ref ->
                ensureActive()
                val photoId = lrrjUuid("photo", ref.removePrefix("images/"))
                val target = File(work, photoId)
                val sha = zip.getInputStream(zip.getEntry(ref)).use {
                    it.writeLimited(target, PHOTO_LIMIT)
                }
                val image = prepare(target, false)
                hashes[photoId] = sha
                if (expected != null) prepared[photoId] = image else {
                    target.delete(); File(target.path + ".thumb").delete()
                }
                progress(5 + (index + 1) * 90 / maxOf(1, refs.size))
            }
            val entries = parsed.map { p ->
                val at = OffsetDateTime.parse(p.date)
                Entry(
                    id = lrrjUuid("entry", p.sourceId),
                    time = at.toInstant().toEpochMilli(),
                    text = p.body,
                    photos = p.images.map {
                        lrrjUuid("photo", it.substringAfterLast('/'))
                    },
                    zone = at.offset.let { if (it.totalSeconds == 0) "UTC" else it.id }
                ).also { it.validate(false) }
            }
            val data = Snapshot(entries, null, hashes)
            val preview = data.compare(snapshot(), digest)
            ensureActive()
            // 导入前备份由调用方在确认前完成（见 Settings）；merge 同事务
            // 写入并产生同步变更，重复/冲突跳过，重复导入幂等。
            val inserted = if (expected != null) {
                // 导入前自动备份当前库到应用私有目录，失败则中止导入。
                val dir = File(context.filesDir, "pre-import-backups").apply { mkdirs() }
                val backup = File(dir, "pre-lrrj-${System.currentTimeMillis()}.zip")
                backup.outputStream().buffered().use { zip(snapshot(), it) {} }
                merge(data, prepared, expected)
            } else 0
            progress(100)
            preview to inserted
        }
    } finally {
        work.deleteRecursively()
    }
}

suspend fun Store.previewLrrj(uri: Uri, progress: (Int) -> Unit = {}): Preview =
    processLrrj(uri, null, progress).first

suspend fun Store.importLrrj(uri: Uri, preview: Preview, progress: (Int) -> Unit = {}): Int =
    processLrrj(uri, preview, progress).second
