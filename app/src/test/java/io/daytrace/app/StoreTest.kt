package io.daytrace.app

import android.content.Context
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StoreTest {
    // AndroidX caches roots by authority across Robolectric sandboxes. Re-attach for this test directory.
    @org.junit.Before fun attachProvider() {
        val info = requireNotNull(context.packageManager.resolveContentProvider(
            "${context.packageName}.files",android.content.pm.PackageManager.GET_META_DATA))
        FileProvider().attachInfo(context,info)
    }
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun document(name: String) = File(context.cacheDir, "camera/$name").also {
        it.parentFile!!.mkdirs()
    }
    private fun uri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.files", file)

    @Test fun draftCommitAndTrashSurviveReopen() = runBlocking(Dispatchers.IO) {
        val original = Entry(text = "初雪 ☃️", time = 1709164800000L, tags = "冬天", weather = "雪")
        Store(context).putDraft(original)
        val store = Store(context)
        assertEquals(original, store.draft())
        store.save(original)
        assertNull(store.draft())
        val second = Entry(text = "夜晚", time = original.time + 1)
        store.save(second)
        val changed = original.copy(text = "春天", favorite = true)
        store.save(original.copy(text = changed.text))
        store.favorite(original.id, true)
        assertEquals(listOf(second, changed), store.entries.first())
        val one = setOf(original.id)
        store.purge(one)
        assertEquals(2, store.entries.first().size)
        store.trash(one, true)
        assertTrue(store.entries.first().last().deleted)
        store.trash(one, false)
        assertEquals(changed, store.entries.first().last())
        store.trash(one, true)
        store.purge(setOf(original.id, second.id))
        assertEquals(listOf(second), Store(context).entries.first())
    }

    @Test fun failedForeignKeyWriteIsAtomic() = runBlocking(Dispatchers.IO) {
        val saved = Entry(text = "safe")
        val draft = saved.copy(text = "draft")
        val store = Store(context)
        store.save(saved)
        store.putDraft(draft)
        val missing = draft.copy(photos = listOf(UUID.randomUUID().toString()))
        assertTrue(runCatching { store.save(missing) }.isFailure)
        assertEquals(saved, store.entries.first().single())
        assertEquals(draft, store.draft())
        assertTrue(runCatching { store.save(saved.copy(text = "a".repeat(1048577))) }.isFailure)
        assertEquals(saved, store.entries.first().single())
    }


    @Test fun independentConcurrentEditsKeepTheDraft() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val rows = List(20) { Entry(text = "测试 $it") }
        val draft = Entry(text = "pending")
        store.putDraft(draft)
        coroutineScope {
            rows.forEachIndexed { index, entry ->
                launch {
                    store.save(entry)
                    if (index % 2 == 0) store.favorite(entry.id, true)
                    if (index % 3 == 0) store.trash(setOf(entry.id), true)
                }
            }
        }
        val expected = rows.mapIndexed { index, entry ->
            entry.copy(favorite = index % 2 == 0, deleted = index % 3 == 0)
        }
        assertEquals(expected.toSet(), store.entries.first().toSet())
        assertEquals(draft, store.draft())
    }

    @Test fun interruptedSaveKeepsBothVersions() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val original = Entry(text = "original")
        val draft = original.copy(text = "revision")
        store.save(original)
        store.putDraft(draft)
        // An injected SQLite abort occurs after inserting the replacement, before draft deletion.
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.execSQL("""CREATE TRIGGER interrupted BEFORE DELETE ON records
                WHEN OLD.slot = 'draft' BEGIN SELECT RAISE(ABORT, 'interrupted'); END""")
            try {
                assertTrue(runCatching { store.save(draft) }.isFailure)
                assertEquals(listOf(original), store.entries.first())
                assertEquals(draft, store.draft())
            } finally {
                db.execSQL("DROP TRIGGER interrupted")
            }
        }
        store.save(draft)
        assertEquals(listOf(draft), store.entries.first())
        assertNull(store.draft())
    }

    @Test fun nativeRestoreRequiresAnIntactBackupOfTheLocalJournal() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val incoming = Entry(text = "归档记录")
        store.save(incoming)
        val archive = uri(document("import.zip"))
        store.export(archive)
        store.trash(setOf(incoming.id), true)
        store.purge(setOf(incoming.id))
        val local = Entry(text = "原有记录")
        store.save(local)
        val preview = store.preview(archive)
        val dir = File(context.filesDir, "pre-import-backups")
        check(!dir.exists())
        dir.writeText("blocked")
        assertTrue(runCatching { store.restore(archive, preview) }.isFailure)
        assertEquals(listOf(local), store.entries.first())
        check(dir.delete())
        assertEquals(1, store.restore(archive, preview))
        val copy = document("before.zip")
        dir.listFiles()!!.single().copyTo(copy, overwrite = true)
        val before = store.preview(uri(copy))
        assertEquals(1, before.entries)
        assertEquals(1, before.duplicates)
        ZipFile(copy).use { zip ->
            val json = JSONObject(zip.getInputStream(zip.getEntry("journal.json")).bufferedReader().readText())
            assertEquals(local.id, json.getJSONArray("entries").getJSONObject(0).getString("id"))
        }
    }

    @Test fun backupMergeConflictsAndPublicFormats() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val first = Entry(text = "=cmd\n<script>\n中文🐈\n\"word\"", tags = "猫", favorite = true)
        val second = Entry(text = "private trash", deleted = true)
        val draft = Entry(text = "private draft")
        store.save(first)
        store.save(second)
        store.putDraft(draft)
        for (format in listOf("json", "md", "html", "csv")) {
            val file = document("test.$format")
            store.export(uri(file), format)
            val contents = file.readText()
            assertFalse(contents.contains(second.text))
            assertFalse(contents.contains(draft.text))
            when (format) {
                "json" -> assertEquals(first.text, JSONObject(contents).getJSONArray("entries")
                    .getJSONObject(0).getString("text"))
                "md", "html" -> assertTrue(contents.contains("&lt;script&gt;"))
                "csv" -> assertTrue(contents.contains("'=cmd"))
            }
        }
        val target = uri(document("test.zip"))
        store.export(target)
        val same = store.preview(target)
        assertEquals(2, same.entries)
        assertEquals(2, same.duplicates)
        assertEquals(0, store.restore(target, same))
        store.putDraft(null)
        store.trash(setOf(first.id), true)
        store.purge(setOf(first.id, second.id))
        val preview = store.preview(target)
        assertTrue(preview.emptyTarget)
        assertEquals(2, store.restore(target, preview))
        assertEquals(setOf(first, second), store.entries.first().toSet())
        assertEquals(draft, store.draft())
        store.save(first.copy(text = "newer"))
        val changed = store.preview(target)
        assertEquals(1, changed.conflicts)
        assertEquals(0, store.restore(target, changed))
        assertEquals("newer", store.entries.first().single { it.id == first.id }.text)
    }

    @Test fun stampMarksRoundTripMergeAndLegacyBackup() = runBlocking(Dispatchers.IO) {
        // 邮票存于事务表（stamps），不再写 SharedPreferences。
        val store = Store(context)
        val marks = mapOf("2024-02-29" to "gaming", "2024-03-01" to "focus", "2024-03-02" to "study")
        marks.forEach { (day, id) -> store.setStamp(java.time.LocalDate.parse(day), id) }
        marks.forEach { (day, id) -> store.setStamp(java.time.LocalDate.parse(day), id) }
        assertEquals(marks, store.snapshot().stamps)
        assertEquals(marks, store.stampMarks())
        store.save(Entry(text = "active", time = 1709164800000L, zone = "UTC"))
        store.save(Entry(text = "trashed", time = 1709251200000L, zone = "UTC", deleted = true))
        // Visible JSON keeps only stamps on days with a non-deleted entry.
        val jsonFile = document("stamps.json")
        store.export(uri(jsonFile), "json")
        val visible = JSONObject(jsonFile.readText()).getJSONObject("stamps")
        assertEquals(1, visible.length())
        assertEquals("gaming", visible.getString("2024-02-29"))
        // Full ZIP carries every mark; clearing locally then restoring refills them.
        val archiveFile = document("stamps.zip")
        val archive = uri(archiveFile)
        store.export(archive)
        val journal = ZipFile(archiveFile).use { zip ->
            JSONObject(zip.getInputStream(zip.getEntry("journal.json")).readBytes().decodeToString())
        }
        assertEquals(1, journal.getInt("version"))
        assertEquals(3, journal.getJSONObject("stamps").length())
        marks.keys.forEach { store.setStamp(java.time.LocalDate.parse(it), null) }
        assertTrue(store.snapshot().stamps.isEmpty())
        val preview = store.preview(archive)
        assertEquals(3, preview.stamps)
        assertEquals(0, preview.stampConflicts)
        store.restore(archive, preview)
        assertEquals(marks, store.snapshot().stamps)
        // A conflicting local mark wins and is counted in the preview.
        store.setStamp(java.time.LocalDate.parse("2024-02-29"), "dog")
        val conflicted = store.preview(archive)
        assertEquals(1, conflicted.stampConflicts)
        store.restore(archive, conflicted)
        assertEquals(marks + ("2024-02-29" to "dog"), store.snapshot().stamps)
        // Rewrite journal.json (no photos in this archive) for legacy/invalid cases.
        fun rewritten(name: String, mutate: (JSONObject) -> Unit) = uri(document(name).also { file ->
            val edited = JSONObject(journal.toString()).also(mutate)
            val bytes = edited.toString().toByteArray()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it) }
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write("{\"version\":1,\"journal.json\":\"$hash\"}".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("journal.json"))
                zip.write(bytes)
                zip.closeEntry()
            }
        })
        // Old backup without stamps must not clear local marks.
        val legacy = rewritten("legacy.zip") { it.remove("stamps") }
        val legacyPreview = store.preview(legacy)
        assertEquals(0, legacyPreview.stamps)
        assertEquals(0, legacyPreview.stampConflicts)
        store.restore(legacy, legacyPreview)
        assertEquals(marks + ("2024-02-29" to "dog"), store.snapshot().stamps)
        // Legacy indices migrate: 48 (retired city plate) maps to travel,
        // truly out-of-range indices are skipped, valid ones previewed.
        val outOfRange = rewritten("range.zip") {
            it.put("stamps", JSONObject(mapOf(
                "2024-02-29" to 3, "2024-03-05" to 999, "2024-03-06" to -1,
                "2024-03-07" to 48, "2024-03-08" to 59)))
        }
        val rangePreview = store.preview(outOfRange)
        assertEquals(3, rangePreview.stamps)
        store.restore(outOfRange, rangePreview)
        assertEquals(marks + mapOf("2024-02-29" to "dog",
            "2024-03-07" to "travel", "2024-03-08" to "mountain"), store.snapshot().stamps)
        // Illegal date key or value type rejects the whole backup.
        for ((name, stamps) in listOf(
            "bad-key.zip" to JSONObject(mapOf("2024-13-01" to 1)),
            "bad-type.zip" to JSONObject(mapOf("2024-03-05" to true)),
            "bad-id.zip" to JSONObject(mapOf("2024-03-05" to "Bad ID!")),
            "bad-shape.zip" to org.json.JSONArray()
        )) {
            val bad = rewritten(name) { it.put("stamps", stamps) }
            assertTrue(name, runCatching { store.preview(bad) }.isFailure)
        }
        assertEquals(marks + mapOf("2024-02-29" to "dog",
            "2024-03-07" to "travel", "2024-03-08" to "mountain"), store.snapshot().stamps)
    }

    @Test fun legacyStampAndAppearancePrefsMigrateOnce() = runBlocking(Dispatchers.IO) {
        // v0.1.3 形态：邮票在 day-stamps 偏好（旧下标 + 稳定 ID + 未知
        // 未来 ID），外观在 appearance 偏好。首次打开迁入事务表。
        val stampPrefs = context.getSharedPreferences("day-stamps", Context.MODE_PRIVATE)
        stampPrefs.edit().clear().putInt("2024-04-01", 0).putInt("2024-04-02", 59)
            .putString("2024-04-03", "future-stamp").putInt("2024-04-04", 999)
            .putString("not-a-date", "study").commit()
        context.getSharedPreferences("appearance", Context.MODE_PRIVATE).edit().clear()
            .putInt("dark", 2).putFloat("scale", 1.15f).putString("language", "en").commit()
        val store = Store(context)
        assertEquals(mapOf("2024-04-01" to "study", "2024-04-02" to "mountain",
            "2024-04-03" to "future-stamp"), store.snapshot().stamps)
        assertEquals(Appearance(2, 1.15f, false, true, "en"), store.appearance())
        // 旧偏好原样保留（迁移备份），但改动旧偏好不再影响读取源。
        assertEquals(0, stampPrefs.getInt("2024-04-01", -1))
        stampPrefs.edit().putString("2024-04-01", "dog").commit()
        assertEquals("study", Store(context).snapshot().stamps["2024-04-01"])
        // 重复打开幂等：标记与数据不变。
        assertEquals(store.snapshot().stamps, Store(context).snapshot().stamps)
    }

    @Test fun invalidArchivesDoNotMutateLocalData() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val record = Entry(text = "keep")
        store.save(record)
        val file = document("attack.zip")
        val target = uri(file)
        store.export(target)
        val preview = store.preview(target)
        file.writeBytes(file.readBytes().dropLast(5).toByteArray())
        assertTrue(runCatching { store.restore(target, preview) }.isFailure)
        assertTrue(runCatching { store.preview(target) }.isFailure)
        fun bad(name: String, body: String, payload: String) {
            ZipOutputStream(file.outputStream()).use { zip ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(body.toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("journal.json"))
                zip.write(payload.toByteArray())
                zip.closeEntry()
            }
        }
        bad("../escape", "{}", "{}")
        assertTrue(runCatching { store.preview(target) }.isFailure)
        assertFalse(File(context.cacheDir, "escape").exists())
        bad("manifest.json", "a".repeat(2000000), "{}")
        assertTrue(runCatching { store.preview(target) }.isFailure)
        for (payload in listOf("{malformed}", """{"version":999}""", """{"version":1,"version":1}""")) {
            val hash = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray())
                .joinToString("") { "%02x".format(it) }
            bad("manifest.json", """{"version":1,"journal.json":"$hash"}""", payload)
            assertTrue(runCatching { store.preview(target) }.isFailure)
        }
        assertEquals(listOf(record), store.entries.first())
    }

    @Test fun corruptDatabaseIsNeverReplaced() = runBlocking(Dispatchers.IO) {
        val db = context.getDatabasePath("daytrace.db")
        db.parentFile!!.mkdirs()
        val damaged = ByteArray(8192) { 0x31 }
        db.writeBytes(damaged)
        assertTrue(runCatching { Store(context).entries.first() }.isFailure)
        assertArrayEquals(damaged, db.readBytes())
    }

    @Test fun unknownSchemaUpgradeFailsClosed() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val original = Entry(text = "schema-v1")
        store.save(original)
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            assertEquals(2, db.version)
            db.version = 3
        }
        assertTrue(runCatching { Store(context).entries.first() }.isFailure)
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.rawQuery("SELECT body FROM records", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(original.text, it.getString(0))
            }
        }
    }

    @Test fun newDatabasePreservesUnknownOriginalsAndCleansPendingImports() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val keep = UUID.randomUUID().toString()
        val pending = UUID.randomUUID().toString()
        store.file(keep).parentFile!!.mkdirs()
        store.file(keep).writeText("unregistered original")
        store.file(pending).writeText("interrupted import")
        val marker = File(context.filesDir, "pending/$pending")
        marker.parentFile!!.mkdirs()
        check(marker.createNewFile())
        assertTrue(store.entries.first().isEmpty())
        assertEquals("unregistered original",store.file(keep).readText())
        assertFalse(store.file(pending).exists())
        assertFalse(marker.exists())
    }

    @Test fun fullDatabaseRollsBackEditAndKeepsDraft() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val saved = Entry(text = "before")
        val draft = saved.copy(text = "in progress")
        store.save(saved)
        store.putDraft(draft)
        // Use the same connection as Store. The page limit is connection-local.
        val field = Store::class.java.getDeclaredField("helper").apply { isAccessible = true }
        val db = (field.get(store) as android.database.sqlite.SQLiteOpenHelper).writableDatabase
        val previous = db.maximumSize
        val pages = db.rawQuery("PRAGMA page_count", null).use { check(it.moveToFirst()); it.getLong(0) }
        db.maximumSize = pages * db.pageSize
        try {
            val failure = runCatching { store.save(saved.copy(text = "字".repeat(250000))) }.exceptionOrNull()
            assertTrue("Unexpected result: $failure", failure is android.database.sqlite.SQLiteFullException)
        } finally {
            db.maximumSize = previous
        }
        val reopened = Store(context)
        assertEquals(listOf(saved),reopened.entries.first())
        assertEquals(draft,reopened.draft())
        reopened.save(draft)
        assertNull(reopened.draft())
    }

    @Test fun backupCannotOverwriteUnregisteredOriginalWithDifferentBytes() = runBlocking(Dispatchers.IO) {
        val source = document("photo.png")
        val bitmap = android.graphics.Bitmap.createBitmap(32,24,android.graphics.Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(android.graphics.Color.CYAN)
        source.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)) }
        bitmap.recycle()
        val store = Store(context)
        val id = store.importPhoto(uri(source), false)
        val item = Entry(photos = listOf(id))
        store.save(item)
        val archive = uri(document("original.zip"))
        store.export(archive)
        store.trash(setOf(item.id), true)
        store.purge(setOf(item.id))
        val copy = store.file(id)
        check(!copy.exists())
        copy.writeText("preserve")
        val preview = store.preview(archive)
        assertTrue(runCatching { store.restore(archive,preview) }.exceptionOrNull() is IllegalArgumentException)
        assertEquals("preserve",copy.readText())
        assertTrue(store.entries.first().isEmpty())
        copy.writeBytes(source.readBytes())
        assertEquals(1,store.restore(archive,preview))
        assertEquals(item,store.entries.first().single())
        assertTrue(store.verify().isEmpty())
    }

    @Test fun concurrentDraftCannotSilentlyReplaceDifferentId() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val original = Entry(text = "remaining")
        store.putDraft(original)
        assertTrue(runCatching { store.putDraft(Entry(text = "other")) }.isFailure)
        assertEquals(original, Store(context).draft())
    }

    @Test fun rejectCentralCrcAndSizeMismatchWithIntactLocalMembers() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val original = Entry(text = "keep")
        store.save(original)
        val file = document("central.zip")
        val target = uri(file)
        store.export(target)
        assertEquals(1, store.preview(target).duplicates)
        val bytes = file.readBytes()
        val end = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val central = end.getInt(bytes.size - 6)
        assertEquals(0x02014b50, end.getInt(central))
        // Change just the central CRC, compressed size or original size.
        for (position in listOf(16, 20, 24)) {
            val mutated = bytes.clone()
            val at = central + position
            mutated[at] = (mutated[at].toInt() xor 1).toByte()
            file.writeBytes(mutated)
            assertTrue("central field $position", runCatching { store.preview(target) }.isFailure)
        }
        assertEquals(listOf(original), store.entries.first())
    }

    @Test fun interruptedRestoreRollsBackPublishedMediaAndRowsOnReopen() = runBlocking(Dispatchers.IO) {
        val store = Store(context)
        val input = document("input.png")
        val bitmap = android.graphics.Bitmap.createBitmap(16, 12, android.graphics.Bitmap.Config.ARGB_8888)
        input.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        val id = store.importPhoto(uri(input), false)
        val row = Entry(text = "restore", photos = listOf(id), zone = "Pacific/Kiritimati")
        store.save(row)
        val target = uri(document("with-photo.zip"))
        store.export(target)
        store.trash(setOf(row.id), true)
        store.purge(setOf(row.id))
        val keep = Entry(text = "existing")
        store.save(keep)
        val preview = store.preview(target)
        context.openOrCreateDatabase("daytrace.db", 0, null).use { db ->
            db.execSQL("""CREATE TRIGGER interrupted BEFORE INSERT ON links
                BEGIN SELECT RAISE(ABORT, 'interrupted'); END""")
            try {
                assertTrue(runCatching { store.restore(target, preview) }.isFailure)
                assertTrue(store.file(id).exists())
            } finally {
                db.execSQL("DROP TRIGGER interrupted")
            }
        }
        val reopened = Store(context)
        assertEquals(listOf(keep), reopened.entries.first())
        assertFalse(reopened.file(id).exists())
        assertEquals(1, reopened.restore(target, reopened.preview(target)))
        assertEquals(setOf(keep, row), reopened.entries.first().toSet())
        assertArrayEquals(input.readBytes(), reopened.file(id).readBytes())
    }

    @Test fun exportPhotoRejectsLocalPathsAndVerifiesBytesBeforeWrite() = runBlocking {
        val store = Store(context)
        val src = document("raw")
        val bitmap = android.graphics.Bitmap.createBitmap(12,16,android.graphics.Bitmap.Config.ARGB_8888)
        src.outputStream().use { check(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG,100,it)) }
        val id = store.importPhoto(uri(src), false)
        val dest = document("copy")
        dest.writeText("untouched")
        assertTrue(runCatching {
            store.savePhotoCopy(id,android.net.Uri.fromFile(dest))
        }.exceptionOrNull() is SecurityException)
        assertEquals("untouched",dest.readText())
        store.savePhotoCopy(id,uri(dest))
        assertArrayEquals(src.readBytes(),dest.readBytes())
        store.file(id).appendText("corrupt")
        assertTrue(runCatching { store.savePhotoCopy(id,uri(dest)) }.isFailure)
        assertArrayEquals(src.readBytes(),dest.readBytes())
    }

    @Test fun providerZeroLengthReadFailsWithoutSpinning() {
        val stalled = object : java.io.InputStream() {
            override fun read() = -1
            override fun read(buffer: ByteArray, off: Int, len: Int) = 0
        }
        assertTrue(runCatching { stalled.transfer(null, 256) }.exceptionOrNull() is java.io.IOException)
    }
}
