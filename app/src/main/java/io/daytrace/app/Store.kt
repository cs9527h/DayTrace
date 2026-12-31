package io.daytrace.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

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

internal data class Snapshot(
    val entries: List<Entry>,
    val draft: Entry?,
    val hashes: Map<String, String>,
    val stamps: Map<String, String> = emptyMap()
)

// The framework default handler may delete a corrupt database. Never create a blank
// library in its place: keep the original files and let the UI report the failure.
private class Database(context: Context) : SQLiteOpenHelper(context, "daytrace.db", null, 1,
    android.database.DatabaseErrorHandler {
        throw android.database.sqlite.SQLiteDatabaseCorruptException("Journal database damaged")
    }
) {
    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
        db.rawQuery("PRAGMA secure_delete=ON", null).use { check(it.moveToFirst() && it.getInt(0) == 1) }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE records (
            slot TEXT PRIMARY KEY NOT NULL, id TEXT NOT NULL, at INTEGER NOT NULL,
            body TEXT NOT NULL, tags TEXT NOT NULL, mood TEXT NOT NULL, weather TEXT NOT NULL,
            favorite INTEGER NOT NULL, deleted INTEGER NOT NULL, zone TEXT NOT NULL,
            CHECK (slot='draft' OR slot=id))""")
        db.execSQL("CREATE INDEX timeline ON records(at DESC, id)")
        db.execSQL("CREATE TABLE media (id TEXT PRIMARY KEY NOT NULL, sha TEXT NOT NULL)")
        db.execSQL("CREATE INDEX digest ON media(sha)")
        db.execSQL("""CREATE TABLE links (
            slot TEXT NOT NULL REFERENCES records(slot) ON DELETE CASCADE,
            photo TEXT NOT NULL REFERENCES media(id),
            pos INTEGER NOT NULL, PRIMARY KEY(slot,pos), UNIQUE(slot,photo))""")
        db.execSQL("CREATE INDEX owners ON links(photo)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error("Missing database migration $oldVersion to $newVersion")
    }
}

private inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    var primary: Throwable? = null
    try {
        val result = block()
        setTransactionSuccessful()
        return result
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        // SQLITE_FULL can roll back automatically. A secondary ROLLBACK error
        // must not replace the actionable failure that caused the rollback.
        try {
            endTransaction()
        } catch (cleanup: Throwable) {
            if (primary == null) throw cleanup
            if (primary !== cleanup) primary.addSuppressed(cleanup)
        }
    }
}

private fun SQLiteDatabase.read(draft: Boolean): List<Entry> {
    val condition = if (draft) "slot='draft'" else "slot!='draft'"
    val links = mutableMapOf<String, MutableList<String>>()
    rawQuery("SELECT slot,photo FROM links WHERE $condition ORDER BY slot,pos", null).use { c ->
        while (c.moveToNext()) links.getOrPut(c.getString(0)) { mutableListOf() }.add(c.getString(1))
    }
    return rawQuery("""SELECT id,at,body,tags,mood,weather,favorite,deleted,zone,slot
        FROM records WHERE $condition ORDER BY at DESC,id""", null).use { c ->
        buildList {
            while (c.moveToNext()) add(Entry(
                c.getString(0), c.getLong(1), c.getString(2), links[c.getString(9)].orEmpty(),
                c.getString(3), c.getString(4), c.getString(5), c.getInt(6) != 0,
                c.getInt(7) != 0, c.getString(8)
            ))
        }
    }
}

private fun SQLiteDatabase.write(entry: Entry, draft: Boolean) {
    entry.validate(draft)
    val slot = if (draft) "draft" else entry.id
    if (draft) {
        rawQuery("SELECT id FROM records WHERE slot='draft'", null).use { current ->
            check(!current.moveToFirst() || current.getString(0) == entry.id) { "Another draft exists" }
        }
    }
    delete("records", "slot=?", arrayOf(slot))
    execSQL("INSERT INTO records VALUES (?,?,?,?,?,?,?,?,?,?)", arrayOf<Any>(
        slot, entry.id, entry.time, entry.text, entry.tags, entry.mood, entry.weather,
        if (entry.favorite) 1 else 0, if (entry.deleted) 1 else 0, entry.zone
    ))
    entry.photos.forEachIndexed { pos, id ->
        execSQL("INSERT INTO links VALUES (?,?,?)", arrayOf<Any>(slot, id, pos))
    }
}

private fun SQLiteDatabase.hashes(): Map<String, String> =
    rawQuery("SELECT id,sha FROM media", null).use { c ->
        buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
    }

/** Single process. Database access and publication of new files share one mutex.
 * Long-running image processing and streaming to SAF run outside the mutex. */
class Store internal constructor(context: Context) {
    internal val context = context.applicationContext as android.app.Application
    companion object {
        @Volatile private var instance: Store? = null
        @Synchronized fun get(context: Context): Store {
            val app = context.applicationContext
            return instance?.takeIf { it.context === app } ?: Store(app).also { instance = it }
        }
    }

    private val helper = Database(this.context)
    private val lock = Mutex()
    private val revision = MutableStateFlow(0L)
    private var initialized = false

    fun file(id: String) = File(context.filesDir, "images/${checkId(id)}")
    fun thumb(id: String) = File(context.filesDir, "thumbs/${checkId(id)}.jpg")

    private fun marker(id: String) = File(context.filesDir, "pending/${checkId(id)}")

    private fun publishNew(id: String, image: Prepared, sha: String) {
        val existing = file(id)
        if (existing.exists()) {
            // A matching backup can re-link a surviving original after database loss.
            require(existing.sha() == sha) { "Unregistered original has different content" }
        } else {
            val pending = marker(id)
            check(pending.parentFile!!.mkdirs() || pending.parentFile!!.isDirectory) {
                "Could not create pending directory" }
            check(pending.createNewFile()) { "Unfinished import, restart before retrying" }
        }
        image.publish(this, id)
    }

    private suspend fun <T> database(block: SQLiteDatabase.() -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val db = helper.writableDatabase
                if (!initialized) {
                    // An empty or replaced database is not proof that a photo is disposable.
                    // Only reclaim unlinked media we registered or marked before publication.
                    val registered = db.hashes().keys
                    db.execSQL("DELETE FROM media WHERE NOT EXISTS (SELECT 1 FROM links WHERE photo=media.id)")
                    val known = db.hashes().keys
                    val pending = File(context.filesDir, "pending").listFiles().orEmpty()
                    val cleanup = (registered - known) + pending.map { it.name }
                    for (id in cleanup) {
                        if (runCatching { checkId(id) }.isFailure) continue
                        if (id !in known) {
                            file(id).delete()
                            thumb(id).delete()
                        }
                        marker(id).delete()
                    }
                    initialized = true
                }
                db.block()
            }
        }

    val entries: Flow<List<Entry>> = revision.map { database { read(false) } }

    suspend fun draft(): Entry? = database { read(true).singleOrNull() }

    suspend fun putDraft(entry: Entry?) = database {
        transaction {
            if (entry == null) execSQL("DELETE FROM records WHERE slot='draft'") else write(entry, true)
        }
    }

    suspend fun save(entry: Entry) = database {
        transaction {
            write(entry, false)
            delete("records", "slot='draft' AND id=?", arrayOf(entry.id))
        }
        revision.value += 1
    }

    suspend fun favorite(id: String, value: Boolean) = database {
        execSQL("UPDATE records SET favorite=? WHERE slot=?", arrayOf<Any>(if (value) 1 else 0, checkId(id)))
        revision.value += 1
    }

    internal suspend fun replaceTag(old: String, replacement: String, expected: Int): Int = database {
        require(expected >= 0 && old != replacement)
        require(Entry(tags = old).tagList() == listOf(old))
        require(replacement.isEmpty() || Entry(tags = replacement).tagList() == listOf(replacement))
        val changed = transaction {
            // Collect only metadata before updating. Never mutate an open cursor's result set.
            val updates = mutableMapOf<String, String>()
            rawQuery("""SELECT slot,tags FROM records WHERE deleted=0 AND slot!='draft'
                AND slot NOT IN (SELECT id FROM records WHERE slot='draft') AND tags!=''""", null).use { c ->
                while (c.moveToNext()) {
                    val slot = c.getString(0)
                    val tags = Entry(id = slot, tags = c.getString(1)).tagList()
                    if (old !in tags) continue
                    val merged = tags.map { if (it == old) replacement else it }
                        .filter(String::isNotEmpty).distinct().joinToString(" ")
                    require(merged.toByteArray().size <= 8192) { "Tags too long" }
                    updates[slot] = merged
                }
            }
            check(updates.size == expected) { "Tag selection changed" }
            updates.forEach { (slot, tags) ->
                execSQL("UPDATE records SET tags=? WHERE slot=?", arrayOf(tags, slot))
            }
            updates.size
        }
        if (changed != 0) revision.value += 1
        changed
    }

    suspend fun trash(ids: Set<String>, deleted: Boolean) = database {
        transaction {
            ids.forEach {
                execSQL("UPDATE records SET deleted=? WHERE slot=?",
                    arrayOf<Any>(if (deleted) 1 else 0, checkId(it)))
            }
        }
        revision.value += 1
    }

    suspend fun purge(ids: Set<String>) = database {
        val candidates = mutableSetOf<String>()
        transaction {
            ids.forEach { id ->
                rawQuery("""SELECT photo FROM links JOIN records USING(slot)
                    WHERE slot=? AND deleted=1""", arrayOf(checkId(id))).use { c ->
                    while (c.moveToNext()) candidates.add(c.getString(0))
                }
                delete("records", "slot=? AND deleted=1", arrayOf(id))
            }
            candidates.retainAll { id ->
                delete("media", "id=? AND NOT EXISTS (SELECT 1 FROM links WHERE photo=?)",
                    arrayOf(id, id)) == 1
            }
        }
        candidates.forEach { file(it).delete(); thumb(it).delete() }
        revision.value += 1
    }

    suspend fun importPhoto(uri: Uri, compact: Boolean): String = withContext(Dispatchers.IO) {
        require(uri.scheme == "content") { "Select a document" }
        val work = staging(context)
        try {
            val source = File(work, "input")
            requireNotNull(context.contentResolver.openInputStream(uri)).use {
                it.writeLimited(source, PHOTO_LIMIT)
            }
            val image = prepare(source, compact)
            val id = UUID.randomUUID().toString()
            val sha = image.original.sha()
            database {
                transaction {
                    check(!file(id).exists()) { "Photo identifier collision" }
                    publishNew(id, image, sha)
                    execSQL("INSERT INTO media VALUES(?,?)", arrayOf(id, sha))
                }
            }
            marker(id).delete()
            id
        } finally {
            work.deleteRecursively()
        }
    }

    // A picker result is untrusted. Never open a file:// path with our own UID.
    // Verify before truncating a destination and after the provider closes it.
    internal suspend fun savePhotoCopy(id: String, target: Uri) = withContext(Dispatchers.IO) {
        if (target.scheme != "content" || target.authority.isNullOrBlank())
            throw SecurityException("Expected a document provider")
        val expected = database {
            rawQuery("SELECT sha FROM media WHERE id=?", arrayOf(checkId(id))).use {
                if (!it.moveToFirst()) throw java.io.IOException("Missing photo")
                it.getString(0)
            }
        }
        val original = file(id)
        if (original.length() !in 1..PHOTO_LIMIT || original.sha() != expected)
            throw java.io.IOException("Original failed verification")
        val resolver = context.contentResolver
        val copied = original.inputStream().use { input ->
            resolver.openOutputStream(target, "wt")?.use { input.transfer(it, PHOTO_LIMIT) }
        }
        if (copied != expected || resolver.openInputStream(target)?.use { it.transfer(null, PHOTO_LIMIT) } != expected)
            throw java.io.IOException("Copy could not be verified")
    }

    internal suspend fun snapshot(): Snapshot = database {
        val all = read(false)
        val draft = read(true).singleOrNull()
        val used = (all + listOfNotNull(draft)).flatMapTo(mutableSetOf()) { it.photos }
        val linked = hashes().filterKeys { it in used }
        check(linked.keys == used) { "Missing attachment metadata" }
        Snapshot(all, draft, linked, stampMarks(context))
    }

    suspend fun verify(): List<String> = withContext(Dispatchers.IO) {
        snapshot().hashes.filter { (id, expected) ->
            runCatching { file(id).sha() }.getOrNull() != expected
        }.keys.toList()
    }

    internal suspend fun merge(snapshot: Snapshot, images: Map<String, Prepared>, expected: Preview): Int =
        database {
            val local = read(false)
            val draft = read(true).singleOrNull()
            val localHashes = hashes()
            val before = Snapshot(local, draft, localHashes, stampMarks(context))
            require(snapshot.compare(before, expected.digest) == expected) { "Preview changed" }
            val existing = local.mapTo(mutableSetOf()) { it.id }
            val additions = snapshot.entries.filterNot { it.id in existing || it.id == draft?.id }
            val newDraft = snapshot.draft?.takeIf { expected.emptyTarget }
            val used = (additions + listOfNotNull(newDraft)).flatMapTo(mutableSetOf()) { it.photos }
            // Re-use validated copies to repair missing or damaged originals. Repair is
            // content-identical according to the existing database and never changes a record.
            snapshot.hashes.forEach { (id, sha) ->
                if (localHashes[id] == sha && (!file(id).isFile || !thumb(id).isFile || file(id).sha() != sha)) {
                    images.getValue(id).publish(this@Store, id)
                }
            }
            transaction {
                used.forEach { id ->
                    val sha = snapshot.hashes.getValue(id)
                    val old = localHashes[id]
                    require(old == null || old == sha) { "Conflicting photo identifier" }
                    if (old == null) {
                        publishNew(id, images.getValue(id), sha)
                        execSQL("INSERT INTO media VALUES(?,?)", arrayOf(id, sha))
                    }
                }
                additions.forEach { write(it, false) }
                if (newDraft != null) write(newDraft, true)
            }
            used.forEach { marker(it).delete() }
            revision.value += 1
            // After the entry transaction: fill in missing stamp marks only,
            // a conflicting local mark is kept. A failure here leaves the
            // entries merged; retrying the restore fills the marks.
            applyStampMarks(context, snapshot.stamps)
            additions.size
        }
}
