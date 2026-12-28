package io.daytrace.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.core.content.FileProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Run on a disposable emulator. No shared storage or real photos required. */
@RunWith(AndroidJUnit4::class)
class MediaLifecycleTest {
    @org.junit.Before fun attachProvider() {
        check(context.packageName.endsWith(".debug"))
        val info = requireNotNull(context.packageManager.resolveContentProvider(
            "${context.packageName}.files",android.content.pm.PackageManager.GET_META_DATA))
        FileProvider().attachInfo(context,info)
    }
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private fun uri(file: File) = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    private fun picture(index: Int): File {
        val image = Bitmap.createBitmap(96, 64, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.rgb(index, 117, 23))
        val file = File(context.cacheDir, "camera/${UUID.randomUUID()}.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        image.recycle()
        return file
    }

    @Test fun imageIntegrityRoundTripAndSharedOwners() = runBlocking(Dispatchers.IO) {
        val store = Store.get(context)
        val input = picture(100)
        val original = input.readBytes()
        val id = store.importPhoto(uri(input), false)
        assertTrue(input.delete())
        val first = Entry(photos = listOf(id))
        val second = Entry(text = "test\n旅程", photos = listOf(id), favorite = true)
        store.putDraft(first)
        store.save(first)
        store.save(second)
        assertTrue(store.thumb(id).length() > 0)
        assertArrayEquals(original, store.file(id).readBytes())
        val archive = File(context.cacheDir, "camera/${UUID.randomUUID()}.zip")
        val target = uri(archive)
        store.export(target)
        store.trash(setOf(first.id), true)
        store.purge(setOf(first.id))
        assertTrue(store.file(id).exists())
        store.trash(setOf(second.id), true)
        store.purge(setOf(second.id))
        assertFalse(store.file(id).exists())
        val preview = store.preview(target)
        assertEquals(2, store.restore(target, preview))
        assertTrue(store.entries.first().containsAll(listOf(first, second)))
        assertArrayEquals(original, store.file(id).readBytes())
        assertFalse(store.verify().contains(id))
        store.file(id).appendText("corrupt")
        assertTrue(store.verify().contains(id))
        assertEquals(0, store.restore(target, store.preview(target)))
        assertArrayEquals(original, store.file(id).readBytes())
        val ids = setOf(first.id, second.id)
        store.trash(ids, true)
        store.purge(ids)
        assertFalse(store.file(id).exists())
        assertFalse(store.thumb(id).exists())
        assertTrue(archive.delete())
    }

    @Test fun hundredImages() = runBlocking(Dispatchers.IO) {
        val store = Store.get(context)
        val start = System.nanoTime()
        val ids = List(100) { index ->
            val input = picture(index)
            store.importPhoto(uri(input), index % 2 == 0).also { input.delete() }
        }
        val entry = Entry(photos = ids)
        store.save(entry)
        assertEquals(entry, store.entries.first().first { it.id == entry.id })
        assertTrue(store.verify().none { it in ids })
        println("MediaScale count=100 ms=${(System.nanoTime() - start) / 1e6}")
        store.trash(setOf(entry.id), true)
        store.purge(setOf(entry.id))
        assertTrue(ids.none { store.file(it).exists() || store.thumb(it).exists() })
    }
}
