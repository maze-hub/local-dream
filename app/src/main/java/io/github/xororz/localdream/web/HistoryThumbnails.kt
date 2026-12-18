package io.github.xororz.localdream.web

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import kotlin.math.max

/**
 * JPEG thumbnails for the web history grid, cached by history id. Images are
 * immutable once stored, so an id names exactly one picture.
 */
internal class HistoryThumbnails(private val dir: File) {
    // Checked once per process: the cache only grows, and the system clears
    // cache directories only when storage runs low.
    @Volatile
    private var bounded = false

    /** The thumbnail of [source], generated on first use; null when it cannot be decoded. */
    @Synchronized
    fun thumbnail(id: Long, source: File): File? {
        val cached = File(dir, "$id.jpg")
        if (cached.isFile) return cached
        boundCache()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(source.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        // Halve until the long edge is below twice the target: the result
        // lands between MIN_EDGE and 2 * MIN_EDGE without a separate rescale.
        var sample = 1
        while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MIN_EDGE) sample *= 2
        val bitmap = BitmapFactory.decodeFile(source.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return null
        val partial = File(dir, "$id.${Thread.currentThread().id}.part")
        return try {
            dir.mkdirs()
            partial.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, QUALITY, it) }
            // Requests for one image can race; only the rename publishes it.
            partial.renameTo(cached)
            cached
        } finally {
            bitmap.recycle()
            partial.delete()
        }
    }

    private fun boundCache() {
        if (bounded) return
        bounded = true
        val total = dir.listFiles()?.sumOf { it.length() } ?: 0L
        if (total > MAX_CACHE_BYTES) dir.listFiles()?.forEach { it.delete() }
    }

    private companion object {
        const val MIN_EDGE = 192
        const val QUALITY = 80
        const val MAX_CACHE_BYTES = 256L * 1024 * 1024
    }
}
