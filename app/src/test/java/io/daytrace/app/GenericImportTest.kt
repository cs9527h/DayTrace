package io.daytrace.app

import android.content.Context
import android.graphics.Bitmap
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 合成样本：全部为虚构内容，不含任何真实日记。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GenericImportTest {
    @org.junit.Before fun attachProvider() {
        val info = requireNotNull(context.packageManager.resolveContentProvider(
            "${context.packageName}.files", android.content.pm.PackageManager.GET_META_DATA))
        FileProvider().attachInfo(context, info)
    }
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun document(name: String) = File(context.cacheDir, "camera/$name").also {
        it.parentFile!!.mkdirs()
    }
    private fun uri(file: File) =
        FileProvider.getUriForFile(context, "${context.packageName}.files", file)

    @Test fun markdownFrontmatterAndPlainText() {
        val front = parseMarkdownImport(
            "---\nid: syn-1\ndate: 2026-01-02 03:04:05\ntitle: 合成标题\n" +
                "tags: [学习, 合成]\nmood: 平静\nweather: 晴\nfavorite: true\n---\n正文一\n")
        assertEquals(ImportFormat.MARKDOWN, front.format)
        val entry = front.entries.single()
        assertEquals("合成标题\n\n正文一", entry.text)
        assertEquals("学习, 合成", entry.tags)
        assertEquals("平静", entry.mood)
        assertTrue(entry.favorite)
        // 同一文件重复解析 ID 稳定（幂等基础）。
        assertEquals(entry.id, parseMarkdownImport(
            "---\nid: syn-1\ndate: 2026-01-02 03:04:05\ntitle: 合成标题\n" +
                "tags: [学习, 合成]\nmood: 平静\nweather: 晴\nfavorite: true\n---\n正文一\n")
            .entries.single().id)

        val plain = parseMarkdownImport("纯文本合成日记\n第二行",
            fileName = "2026-02-03-note.md", fallbackTime = 123L)
        assertEquals("纯文本合成日记\n第二行", plain.entries.single().text)
        // 文件名日期优先于兜底时间。
        assertTrue(plain.entries.single().time > 123L)

        val multi = parseMarkdownImport(
            "---\ndate: 2026-01-01\n---\n第一篇\n\n" +
                "---\ndate: 2026-01-02\ntags:\n  - 甲\n  - 乙\n---\n第二篇\n")
        assertEquals(2, multi.entries.size)
        assertEquals("甲, 乙", multi.entries[1].tags)
    }

    @Test fun markdownExportCopyRoundTrips() {
        val parsed = parseMarkdownImport(
            "## 2026-01-02T03:04:05+08:00\n\n<small>★ · 晴 · 合成</small>\n\n" +
                "<pre>正文 &lt;合成&gt; &amp; 符号</pre>\n\n")
        val entry = parsed.entries.single()
        assertEquals("正文 <合成> & 符号", entry.text)
        assertTrue(entry.favorite)
        assertEquals("晴, 合成", entry.tags)
    }

    @Test fun genericJsonShapes() {
        val array = parseJsonImport(
            """[{"id":"syn-a","date":"2026-01-02T03:04:05+08:00","text":"合成甲",
               "tags":["甲","乙"],"mood":"好","favorite":true},
              {"created_at":1767225600000,"content":"合成乙"},
              {"text":"无日期跳过"}]""")
        assertEquals(ImportFormat.JSON, array.format)
        assertEquals(2, array.entries.size)
        assertEquals(1, array.skipped)
        assertEquals("甲, 乙", array.entries[0].tags)

        // 自家 JSON 导出形状：UUID 沿用，往返幂等。
        val own = parseJsonImport(
            """{"version":1,"entries":[{"id":"123e4567-e89b-12d3-a456-426614174000",
               "time":1767225600000,"zone":"Asia/Shanghai","text":"合成自家",
               "tags":"","mood":"","weather":"","favorite":false,"deleted":false,
               "photos":[]}],"media":{},"stamps":{}}""")
        assertEquals("123e4567-e89b-12d3-a456-426614174000", own.entries.single().id)
        assertEquals("Asia/Shanghai", own.entries.single().zone)
    }

    @Test fun csvQuotingAndOwnExport() {
        val parsed = parseCsvImport(
            "id,time,zone,text,tags,mood,weather,favorite,photos\r\n" +
                "\"123e4567-e89b-12d3-a456-426614174001\",\"2026-01-02T03:04:05+08:00\"," +
                "\"Asia/Shanghai\",\"合成,\"\"引号\"\"\n换行\",\"甲,乙\",\"\",\"晴\",\"true\",\"\"\r\n" +
                ",2026-01-03,Asia/Shanghai,'=公式防护,,,,false,\r\n")
        assertEquals(ImportFormat.CSV, parsed.format)
        assertEquals(2, parsed.entries.size)
        assertEquals("合成,\"引号\"\n换行", parsed.entries[0].text)
        assertEquals("=公式防护", parsed.entries[1].text)
        assertThrows(Exception::class.java) { parseCsvImport("a,b\n1,2\n") }
    }

    @Test fun dayOneJsonMapping() {
        val parsed = parseJsonImport(
            """{"metadata":{"version":"1.0"},"entries":[
              {"uuid":"123E4567-E89B-12D3-A456-426614174002",
               "creationDate":"2026-01-02T03:04:05Z","timeZone":"Asia/Shanghai",
               "text":"合成 Day One\n\n![](dayone-moment://ABC123)\n\n尾段",
               "tags":["合成"],"starred":true,
               "weather":{"conditionsDescription":"晴","temperatureCelsius":3},
               "photos":[{"identifier":"ABC123","type":"jpeg","md5":"synthetic"}]}]}""")
        assertEquals(ImportFormat.DAY_ONE, parsed.format)
        val entry = parsed.entries.single()
        assertEquals("123e4567-e89b-12d3-a456-426614174002", entry.id)
        assertEquals("Asia/Shanghai", entry.zone)
        assertEquals("合成 Day One\n\n尾段", entry.text)
        assertEquals("晴", entry.weather)
        assertTrue(entry.favorite)
        assertEquals(listOf("ABC123"), entry.photoRefs)
    }

    @Test fun journeyJsonMapping() {
        val parsed = parseJsonImport(
            """[{"id":"syn-journey-1","date_journal":1767225600000,
               "timezone":"Asia/Shanghai",
               "text":"<p>合成 Journey</p><p>第二段<br>换行</p>",
               "preview_text":"合成","mood":2,"favourite":true,
               "tags":["合成"],"weather":{"description":"多云","degree_c":5},
               "photos":["syn-photo.jpg"]}]""")
        assertEquals(ImportFormat.JOURNEY, parsed.format)
        val entry = parsed.entries.single()
        assertEquals("合成 Journey\n\n第二段\n换行", entry.text)
        assertEquals("多云", entry.weather)
        // 数字 mood 映射未知，不猜测。
        assertEquals("", entry.mood)
        assertTrue(entry.favorite)
        assertEquals(listOf("syn-photo.jpg"), entry.photoRefs)
    }

    @Test fun conflictingIdsNeverDiscardTheSecondVersion() {
        assertThrows(IllegalArgumentException::class.java) {
            parseJsonImport("""[{"id":"same","date":"2026-01-02","text":"甲"},
                                {"id":"same","date":"2026-01-02","text":"乙"}]""")
        }
    }

    @Test fun duplicatesInsideFileAreSkipped() {
        val parsed = parseJsonImport(
            """[{"id":"same","date":"2026-01-02","text":"合成一"},
               {"id":"same","date":"2026-01-02","text":"合成一"}]""")
        assertEquals(1, parsed.entries.size)
        assertEquals(1, parsed.skipped)
        assertThrows(Exception::class.java) { parseJsonImport("[]") }
        assertThrows(Exception::class.java) { parseMarkdownImport("  \n") }
    }

    private fun syntheticPng(): ByteArray {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF336699.toInt())
        return ByteArrayOutputStream().also {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        }.toByteArray()
    }

    private fun zipFile(name: String, members: Map<String, ByteArray>): File {
        val file = document(name)
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            members.forEach { (member, bytes) ->
                zip.putNextEntry(ZipEntry(member))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return file
    }

    @Test fun storeImportIsIdempotentWithPreBackup() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val file = document("synthetic.md").apply {
            writeText("---\ndate: 2026-03-04 05:06:07\ntags: [合成]\n---\n合成导入正文\n")
        }
        val preview = store.previewDiaryImport(uri(file))
        assertEquals(ImportFormat.MARKDOWN, preview.format)
        assertEquals(1, preview.preview.entries)
        assertEquals(0, preview.preview.duplicates)
        assertEquals(1, store.importDiary(uri(file), preview))
        assertEquals("合成导入正文", store.entries.first().single().text)
        // 导入前自动备份已落盘。
        val backups = File(context.filesDir, "pre-import-backups")
            .listFiles { f -> f.name.startsWith("pre-") }
        assertTrue(backups?.isNotEmpty() == true)
        // 重复导入：预览报已有，实际零新增。
        val again = store.previewDiaryImport(uri(file))
        assertEquals(1, again.preview.duplicates)
        assertEquals(0, store.importDiary(uri(file), again))
        assertEquals(1, store.entries.first().size)
    }

    @Test fun dayOneZipWithPhotoImports() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val journal = """{"metadata":{"version":"1.0"},"entries":[
            {"uuid":"123E4567-E89B-12D3-A456-426614174003",
             "creationDate":"2026-01-02T03:04:05Z","timeZone":"Asia/Shanghai",
             "text":"合成带图\n\n![](dayone-moment://SYNPHOTO1)",
             "photos":[{"identifier":"SYNPHOTO1","type":"png"}]}]}"""
        val file = zipFile("dayone.zip", mapOf(
            "Journal.json" to journal.toByteArray(),
            "photos/SYNPHOTO1.png" to syntheticPng()
        ))
        val preview = store.previewDiaryImport(uri(file))
        assertEquals(ImportFormat.DAY_ONE, preview.format)
        assertEquals(1, preview.preview.photos)
        assertEquals(0, preview.missingPhotos)
        assertEquals(1, store.importDiary(uri(file), preview))
        val entry = store.entries.first().single()
        assertEquals(1, entry.photos.size)
        assertTrue(store.file(entry.photos.single()).isFile)
        val again = store.previewDiaryImport(uri(file))
        assertEquals(1, again.preview.duplicates)
        assertEquals(0, store.importDiary(uri(file), again))
    }

    @Test fun markdownZipAndLrrjStillWork() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val mdZip = zipFile("notes.zip", mapOf(
            "2026-04-05.md" to "合成压缩包日记\n\n![图](images/syn.png)\n".toByteArray(),
            "images/syn.png" to syntheticPng()
        ))
        val mdPreview = store.previewDiaryImport(uri(mdZip))
        assertEquals(ImportFormat.MARKDOWN, mdPreview.format)
        assertEquals(1, mdPreview.preview.photos)
        assertEquals(1, store.importDiary(uri(mdZip), mdPreview))
        assertEquals("合成压缩包日记", store.entries.first().single().text)

        val lrrj = zipFile("lrrj.zip", mapOf(
            "manifest.json" to
                """{"format":"lrrj","version":2,"count":1}""".toByteArray(),
            "diaries/1.md" to ("---\nid: \"syn-lrrj-1\"\n" +
                "date: \"2026-01-02T03:04:05+08:00\"\nimages: []\n---\n合成旅人\n")
                .toByteArray()
        ))
        val lrrjPreview = store.previewDiaryImport(uri(lrrj))
        assertEquals(ImportFormat.LRRJ, lrrjPreview.format)
        assertEquals(1, store.importDiary(uri(lrrj), lrrjPreview))
        assertEquals(2, store.entries.first().size)
        val again = store.previewDiaryImport(uri(lrrj))
        assertEquals(1, again.preview.duplicates)
        assertEquals(0, store.importDiary(uri(lrrj), again))
    }
}
