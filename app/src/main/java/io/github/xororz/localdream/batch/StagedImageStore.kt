package io.github.xororz.localdream.batch

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.SequenceInputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Why an uploaded image was refused; [code] is the HTTP status to answer with. */
class StagedImageException(val code: Int, message: String) : IOException(message)

/**
 * Images uploaded for a batch queue, kept on disk so a queue of many large
 * pictures never has to live in memory. Only ids handed out by [stage] resolve,
 * so a request can never name a file of its own choosing.
 */
class StagedImageStore(
    private val dir: File,
    private val maxImageBytes: Long,
    private val maxTotalBytes: Long,
) {
    private val images = ConcurrentHashMap<String, StagedImage>()

    /** Removes what an earlier run left behind; ids from then are gone anyway. */
    @Synchronized
    fun deleteLeftovers() {
        dir.listFiles()?.forEach { it.deleteRecursively() }
        images.clear()
    }

    /** Accepts a PNG or JPEG of at most [declaredBytes] (-1 when unknown). */
    @Synchronized
    fun stage(declaredBytes: Long, input: InputStream): StagedImage {
        if (declaredBytes > maxImageBytes) throw tooLarge()
        val head = ByteArray(SNIFF_BYTES)
        var filled = 0
        while (filled < head.size) {
            val count = input.read(head, filled, head.size - filled)
            if (count < 0) break
            filled += count
        }
        val (mime, extension) = sniff(head, filled) ?: throw unsupported()

        val staged = images.values.sumOf { it.bytes }
        if (declaredBytes >= 0 && staged + declaredBytes > maxTotalBytes) throw full()
        val target = File(dir, "${UUID.randomUUID()}.$extension")
        val partial = File(dir, "${target.name}.part")
        try {
            dir.mkdirs()
            val body: InputStream = SequenceInputStream(ByteArrayInputStream(head, 0, filled), input)
            var written = 0L
            partial.outputStream().use { output ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = body.read(buffer)
                    if (count < 0) break
                    written += count
                    if (written > maxImageBytes) throw tooLarge()
                    if (staged + written > maxTotalBytes) throw full()
                    output.write(buffer, 0, count)
                }
                runCatching { output.fd.sync() }
            }
            if (written < MIN_IMAGE_BYTES) throw unsupported()
            if (!partial.renameTo(target)) throw IOException("could not store upload")
            val image = StagedImage(UUID.randomUUID().toString(), target, written, mime)
            images[image.id] = image
            return image
        } catch (e: Exception) {
            partial.delete()
            throw e
        }
    }

    fun get(id: String): StagedImage? = images[id]?.takeIf { it.file.isFile }

    /** Deletes every staged image whose id is not in [ids]. */
    @Synchronized
    fun keepOnly(ids: Collection<String>) {
        val keep = ids.toSet()
        images.keys.filter { it !in keep }.forEach { id -> images.remove(id)?.file?.delete() }
    }

    @Synchronized
    fun clear() {
        images.values.forEach { it.file.delete() }
        images.clear()
        dir.listFiles()?.forEach { it.deleteRecursively() }
    }

    private fun sniff(bytes: ByteArray, length: Int): Pair<String, String>? = when {
        length >= PNG_SIGNATURE.size && PNG_SIGNATURE.indices.all { bytes[it] == PNG_SIGNATURE[it] } ->
            "image/png" to "png"

        length >= JPEG_SIGNATURE.size && JPEG_SIGNATURE.indices.all { bytes[it] == JPEG_SIGNATURE[it] } ->
            "image/jpeg" to "jpg"

        else -> null
    }

    private fun tooLarge() = StagedImageException(413, "图片超过大小限制")
    private fun unsupported() = StagedImageException(415, "仅支持 PNG 或 JPEG 图片")
    private fun full() = StagedImageException(507, "暂存空间已满，请先提交或清空队列")

    private companion object {
        val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
        const val SNIFF_BYTES = 8

        // Less than this cannot be a decodable image, whatever the header said.
        const val MIN_IMAGE_BYTES = 64
    }
}
