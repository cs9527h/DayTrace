package io.daytrace.app

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.core.content.edit
import androidx.core.net.toUri
import kotlinx.coroutines.ensureActive
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.TimeUnit

private const val TASK = "daytrace.backup"
private const val ACCESS = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
private fun Context.backups() = getSharedPreferences("backups", Context.MODE_PRIVATE)

suspend fun Store.schedule(tree: Uri?, days: Int, keep: Int) = withContext(Dispatchers.IO) {
    require(days in setOf(0, 1, 7))
    val prefs = context.backups()
    val previous = prefs.getString("tree", null)
    val manager = WorkManager.getInstance(context)
    if (days == 0) {
        manager.cancelUniqueWork(TASK).result.get()
        check(prefs.edit().remove("tree").putInt("days", 0).commit())
    } else {
        require(tree != null && tree.scheme == "content" && keep in 1..100)
        context.contentResolver.takePersistableUriPermission(tree, ACCESS)
        val root = requireNotNull(DocumentFile.fromTreeUri(context, tree))
        require(root.isDirectory && root.canWrite() && root.canRead()) { "Folder access denied" }
        val work = PeriodicWorkRequestBuilder<ScheduledBackup>(days.toLong(), TimeUnit.DAYS)
            .setConstraints(Constraints.Builder().setRequiresStorageNotLow(true).build())
            .build()
        val change = prefs.edit().putString("tree", tree.toString()).putInt("days", days)
            .putInt("keep", keep).putBoolean("failed", false)
        if (previous != tree.toString()) change.remove("history").remove("last")
        check(change.commit())
        try {
            manager.enqueueUniquePeriodicWork(TASK, ExistingPeriodicWorkPolicy.UPDATE, work).result.get()
        } catch (failure: Exception) {
            prefs.edit {
                putBoolean("failed", true)
                putInt("days", 0)
            }
            throw failure
        }
    }
    if (previous != null && (days == 0 || previous != tree.toString())) {
        try {
            context.contentResolver.releasePersistableUriPermission(previous.toUri(), ACCESS)
        } catch (_: SecurityException) {
            // The provider or user has already revoked the grant.
        }
    }
    Unit
}

class ScheduledBackup(context: Context, parameters: WorkerParameters) :
    CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val prefs = applicationContext.backups()
        val tree = prefs.getString("tree", null) ?: return@withContext Result.success()
        val days = prefs.getInt("days", 0)
        if (days == 0) return@withContext Result.success()
        val keep = prefs.getInt("keep", 7).coerceIn(1, 100)
        var destination: DocumentFile? = null
        var verified = false
        try {
            val store = Store.get(applicationContext)
            val root = requireNotNull(DocumentFile.fromTreeUri(applicationContext, tree.toUri()))
            val name = "DayTrace-${System.currentTimeMillis()}-${UUID.randomUUID()}.zip"
            destination = requireNotNull(root.createFile("application/zip", name))
            val previousValue = prefs.getString("history", "").orEmpty()
            val previous = previousValue.lines().filter { it.isNotEmpty() }
            // Some providers reuse document IDs. Never truncate an earlier backup or
            // later delete the newly verified replacement through an old URI.
            check(previous.none { it.substringAfter(' ') == destination!!.uri.toString() }) {
                "Reused backup destination"
            }
            fun checkPolicy() {
                ensureActive()
                check(prefs.getString("tree", null) == tree && prefs.getInt("days", 0) == days &&
                    prefs.getInt("keep", 7) == keep && prefs.getString("history", "").orEmpty() == previousValue) {
                    "Backup policy changed"
                }
            }
            checkPolicy()
            store.export(destination!!.uri)
            val checked = store.preview(destination!!.uri)
            verified = true
            checkPolicy()
            // Delete only our own previous URI with a matching digest after a verified replacement.
            val history = previous + "${checked.digest} ${destination!!.uri}"
            val obsolete = history.dropLast(keep)
            val retained = history.takeLast(keep)
            val children = if (obsolete.isEmpty()) emptyMap() else root.listFiles().associateBy { it.uri }
            for (item in obsolete) {
                val uri = item.substringAfter(' ').toUri()
                val child = children[uri] ?: continue
                if (!child.isFile || child.name?.startsWith("DayTrace-") != true) continue
                val digest = applicationContext.contentResolver.openInputStream(uri)?.use {
                    it.transfer(null, Long.MAX_VALUE)
                }
                checkPolicy()
                if (digest == item.substringBefore(' ')) check(child.delete()) { "Retention failed" }
            }
            checkPolicy()
            check(prefs.edit().putString("history", retained.joinToString("\n"))
                .putLong("last", System.currentTimeMillis()).putBoolean("failed", false).commit())
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Never leave a partial/unverified backup behind to be mistaken
            // for a good one or to accumulate on every retry.
            if (!verified) runCatching { destination?.delete() }
            if (prefs.getString("tree", null) != tree || prefs.getInt("days", 0) == 0) {
                return@withContext Result.failure()
            }
            prefs.edit { putBoolean("failed", true) }
            if (runAttemptCount < 2) Result.retry() else Result.failure()
        }
    }
}
