package io.daytrace.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import androidx.core.graphics.scale
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID

internal const val PHOTO_LIMIT = 64L * 1024 * 1024

internal fun staging(context: Context): File {
    val parent = File(context.cacheDir, "daytrace")
    val cutoff = System.currentTimeMillis() - 86400000L
    parent.listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
    return File(parent, UUID.randomUUID().toString()).also { check(it.mkdirs()) }
}

internal fun InputStream.transfer(output: OutputStream?, limit: Long): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(65536)
    var total = 0L
    while (true) {
        val count = read(buffer)
        if (count == -1) break
        if (count == 0) throw java.io.IOException("Provider returned no data")
        total += count
        require(total <= limit) { "File too large" }
        digest.update(buffer, 0, count)
        output?.write(buffer, 0, count)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun InputStream.writeLimited(file: File, limit: Long): String =
    file.outputStream().use { output -> transfer(output, limit).also { output.fd.sync() } }

internal fun File.sha() = inputStream().use { it.transfer(null, Long.MAX_VALUE) }

internal class Prepared(val original: File, private val thumbnail: File) {
    fun publish(store: Store, id: String) {
        val target = store.file(id)
        val small = store.thumb(id)
        target.parentFile!!.mkdirs()
        small.parentFile!!.mkdirs()
        check(original.renameTo(target)) { "Cannot store photo" }
        check(thumbnail.renameTo(small)) { "Cannot store thumbnail" }
    }
}

private fun Bitmap.jpeg(destination: File, quality: Int) {
    FileOutputStream(destination).use {
        check(compress(Bitmap.CompressFormat.JPEG, quality, it)) { "Cannot encode photo" }
        it.fd.sync()
    }
}

/** Only decode a sampled bitmap. Original bytes remain unchanged unless compact is requested. */
internal fun prepare(input: File, compact: Boolean): Prepared {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(input.path, options)
    require(options.outMimeType in setOf("image/jpeg", "image/png", "image/webp",
        "image/gif", "image/heif", "image/heic", "image/avif", "image/bmp") &&
        options.outWidth in 1..32768 && options.outHeight in 1..32768 &&
        options.outWidth.toLong() * options.outHeight <= 128_000_000L) { "Unsupported photo" }

    val size = maxOf(options.outHeight, options.outWidth)
    val limit = if (compact) 2048 else 640
    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (size / options.inSampleSize > limit) options.inSampleSize *= 2
    val bitmap = requireNotNull(BitmapFactory.decodeFile(input.path, options)) { "Damaged photo" }
    val orientation = ExifInterface(input)
    val matrix = Matrix().apply {
        if (orientation.isFlipped) postScale(-1f, 1f)
        postRotate(orientation.rotationDegrees.toFloat())
    }
    val upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (upright !== bitmap) bitmap.recycle()
    val original = if (compact) File(input.path + ".jpg") else input
    val thumbnail = File(input.path + ".thumb")
    try {
        if (compact) upright.jpeg(original, 90)
        val ratio = minOf(1f, 480f / maxOf(upright.width, upright.height))
        val small = upright.scale(maxOf(1, (upright.width * ratio).toInt()),
            maxOf(1, (upright.height * ratio).toInt()), true)
        try {
            small.jpeg(thumbnail, 83)
        } finally {
            if (small !== upright) small.recycle()
        }
        return Prepared(original, thumbnail)
    } finally {
        upright.recycle()
    }
}
