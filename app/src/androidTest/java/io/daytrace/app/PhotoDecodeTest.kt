package io.daytrace.app

import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import coil.compose.AsyncImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoDecodeTest {
    @get:Rule val ui = createComposeRule()

    /** A 16-bit RGBA PNG with no metadata. Reproduces the API 26 hardware bitmap path. */
    private fun write16BitPng(destination: File) {
        DataOutputStream(destination.outputStream()).use { out ->
            fun chunk(name: String, data: ByteArray) {
                val type = name.toByteArray(Charsets.US_ASCII)
                val crc = CRC32().apply { update(type); update(data) }
                out.writeInt(data.size)
                out.write(type)
                out.write(data)
                out.writeInt(crc.value.toInt())
            }
            out.writeInt(0x89504e47.toInt())
            out.writeInt(0x0d0a1a0a)
            val header = ByteArrayOutputStream()
            DataOutputStream(header).use {
                it.writeInt(640)
                it.writeInt(640)
                it.write(byteArrayOf(16, 6, 0, 0, 0))
            }
            chunk("IHDR", header.toByteArray())
            val pixels = ByteArrayOutputStream()
            val row = ByteArray(1 + 640 * 8)
            for (x in 0 until 640) {
                row[x * 8 + 3] = 0xff.toByte()
                row[x * 8 + 4] = 0xff.toByte()
                row[x * 8 + 7] = 0xff.toByte()
                row[x * 8 + 8] = 0xff.toByte()
            }
            DeflaterOutputStream(pixels).use { deflater ->
                repeat(640) { deflater.write(row) }
            }
            chunk("IDAT", pixels.toByteArray())
            chunk("IEND", byteArrayOf())
        }
    }

    @Test fun fullSizeRequestFor16BitPngUsesSoftwareBitmap() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        check(context.packageName.endsWith(".debug"))
        val file = File.createTempFile("sample", ".png", context.cacheDir)
        try {
            write16BitPng(file)
            var bitmap: Bitmap? = null
            var error: Throwable? = null
            ui.setContent {
                val request = localPhotoRequest(file, 1536)
                SideEffect { assertFalse(request.allowHardware) }
                AsyncImage(model = request, contentDescription = "test", modifier = Modifier.fillMaxSize(),
                    onSuccess = { bitmap = (it.result.drawable as BitmapDrawable).bitmap },
                    onError = { error = it.result.throwable })
            }
            ui.waitUntil(20_000) { ui.runOnIdle { error != null || bitmap != null } }
            ui.runOnIdle {
                error?.let { throw it }
                val result = requireNotNull(bitmap)
                assertNotEquals(Bitmap.Config.HARDWARE, result.config)
                assertEquals(640, result.width)
                assertEquals(640, result.height)
                assertEquals(android.graphics.Color.GREEN, result.getPixel(320,320))
            }
        } finally {
            check(file.delete())
        }
    }
}
