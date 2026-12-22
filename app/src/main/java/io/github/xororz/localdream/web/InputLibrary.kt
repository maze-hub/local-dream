package io.github.xororz.localdream.web

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Properties
import kotlin.random.Random

/** One picture kept in the library. */
data class InputImage(
    val id: Long,
    val file: File,
    val name: String,
    val mime: String,
    val bytes: Long,
    val width: Int,
    val height: Int,
    val createdAt: Long,
    // SHA-256 of the file, to recognise a picture that is already kept.
    val digest: String,
    // The folder it is filed under; [InputLibrary.NO_FOLDER] when it is not.
    val folder: String = InputLibrary.NO_FOLDER,
)

/**
 * The outcome of [InputLibrary.add]: the entry, whether it was already there, and
 * whether a picture that was already there has now been filed under the folder
 * it was sent to.
 */
data class Added(
    val image: InputImage,
    val existed: Boolean,
    val filed: Boolean = false,
)

/** Why a picture or folder was not accepted; [code] is the HTTP status to answer with. */
class InputLibraryException(val code: Int, message: String) : IOException(message)

/**
 * Pictures that came from a browser and are kept on the device: the source
 * pictures of batch tasks, and anything sent over just to be kept. Each
 * picture is one file plus a small sidecar with its name, size and folder, so
 * the library survives restarts without an index that can go stale. Files are
 * only ever reached through ids handed out here.
 *
 * The same picture is kept once: a second upload with the same content
 * resolves to the entry that already exists.
 *
 * Folders are names, not directories: a picture's folder is written in its
 * sidecar, and the list of folders (empty ones included) in one small file.
 */
class InputLibrary(
    private val dir: File,
    private val maxImageBytes: Long,
    private val maxTotalBytes: Long,
    // Ids stay below 2^53 so a browser can hold them exactly.
    private val newId: () -> Long = { Random.nextLong(1L, 1L shl 52) },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val byId = LinkedHashMap<Long, InputImage>()
    private val byDigest = HashMap<String, InputImage>()
    private val folders = LinkedHashSet<String>()
    private var loaded = false

    /** What the directory holds, newest first; only [folder]'s pictures when one is named. */
    @Synchronized
    fun list(folder: String? = null): List<InputImage> {
        ensureLoaded()
        // A picture removed outside the app is dropped from the list as well.
        byId.values.filter { !it.file.isFile }.forEach { remove(it) }
        return byId.values
            .filter { folder == null || it.folder == folder }
            .sortedWith(compareByDescending<InputImage> { it.createdAt }.thenByDescending { it.id })
    }

    /** Every folder, empty ones included, in the order they were created. */
    @Synchronized
    fun folders(): List<String> {
        ensureLoaded()
        return folders.toList()
    }

    @Synchronized
    fun get(id: Long): InputImage? {
        ensureLoaded()
        val image = byId[id] ?: return null
        if (image.file.isFile) return image
        remove(image)
        return null
    }

    @Synchronized
    fun totalBytes(): Long {
        ensureLoaded()
        return byId.values.sumOf { it.bytes }
    }

    /**
     * Copies a PNG or JPEG from [input] into the library and returns its
     * entry, or the equal entry that was kept before. [dimensions] reads the
     * pixel size of the stored file, or returns null when it cannot. [folder]
     * files the picture under that name, creating the folder when needed. A
     * picture that is already kept is not copied again: it is filed under
     * [folder] when one is named, and left where it is otherwise.
     *
     * [input] is read to its end but left open: it may be a request body whose
     * socket still has to carry the answer.
     */
    @Synchronized
    fun add(
        declaredBytes: Long,
        input: InputStream,
        name: String,
        dimensions: (File) -> Pair<Int, Int>? = { null },
        folder: String = NO_FOLDER,
    ): Added {
        ensureLoaded()
        val target = folderOrNone(folder)
        if (declaredBytes > maxImageBytes) throw InputLibraryException(413, "图片超过大小限制")
        dir.mkdirs()
        val partial = File(dir, "${clock()}-${newId()}.part")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var written = 0L
            partial.outputStream().use { output ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    written += count
                    if (written > maxImageBytes) throw InputLibraryException(413, "图片超过大小限制")
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                }
            }
            if (written < MIN_IMAGE_BYTES) throw unsupported()
            val (mime, extension) = sniff(partial) ?: throw unsupported()
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            // The same content is already here: keep that entry, not a copy.
            byDigest[hash]?.let { existing ->
                if (existing.file.isFile) {
                    partial.delete()
                    // A picture dropped into a folder is filed there, not copied;
                    // one sent outside every folder stays where it is.
                    val intoFolder = target != NO_FOLDER && existing.folder != target
                    return Added(
                        image = if (intoFolder) refile(existing, target) else existing,
                        existed = true,
                        filed = intoFolder,
                    )
                }
                remove(existing)
            }
            // Checked once the picture is known to be new, so sending the same
            // picture again still works on a full library.
            if (byId.values.sumOf { it.bytes } + written > maxTotalBytes) throw full()
            val id = newId()
            val file = File(dir, "$id.$extension")
            if (!partial.renameTo(file)) throw IOException("could not store picture")
            val (width, height) = dimensions(file) ?: (0 to 0)
            val image = InputImage(id, file, cleanName(name, extension), mime, written, width, height, clock(), hash, target)
            write(image)
            byId[id] = image
            byDigest[hash] = image
            if (target != NO_FOLDER && folders.add(target)) writeFolders()
            return Added(image, existed = false)
        } catch (e: Exception) {
            partial.delete()
            throw e
        }
    }

    /** Removes the named pictures; returns how many were deleted. */
    @Synchronized
    fun delete(ids: Collection<Long>): Int {
        ensureLoaded()
        return ids.count { id -> byId[id]?.let { remove(it) } != null }
    }

    /** Files the named pictures under [folder], which must exist; returns how many moved. */
    @Synchronized
    fun move(ids: Collection<Long>, folder: String): Int {
        ensureLoaded()
        val target = folderOrNone(folder)
        if (target != NO_FOLDER && target !in folders) throw missingFolder()
        return ids.count { id ->
            val image = byId[id] ?: return@count false
            if (image.folder == target) {
                false
            } else {
                refile(image, target)
                true
            }
        }
    }

    /** Adds an empty folder. */
    @Synchronized
    fun createFolder(name: String) {
        ensureLoaded()
        val cleaned = cleanFolder(name)
        if (!folders.add(cleaned)) throw InputLibraryException(409, "已存在同名文件夹")
        writeFolders()
    }

    /** Renames a folder; returns how many pictures it holds. */
    @Synchronized
    fun renameFolder(from: String, to: String): Int {
        ensureLoaded()
        val source = folderOrNone(from)
        if (source == NO_FOLDER || source !in folders) throw missingFolder()
        val target = cleanFolder(to)
        if (target == source) return 0
        if (target in folders) throw InputLibraryException(409, "已存在同名文件夹")
        val held = byId.values.filter { it.folder == source }
        held.forEach { refile(it, target) }
        folders.remove(source)
        folders.add(target)
        writeFolders()
        return held.size
    }

    /** Removes a folder; its pictures stay, unfiled. Returns how many there were. */
    @Synchronized
    fun deleteFolder(name: String): Int {
        ensureLoaded()
        val source = folderOrNone(name)
        if (source == NO_FOLDER || source !in folders) throw missingFolder()
        val held = byId.values.filter { it.folder == source }
        held.forEach { refile(it, NO_FOLDER) }
        folders.remove(source)
        writeFolders()
        return held.size
    }

    /** Reads what earlier runs left, and drops files that belong to no entry. */
    @Synchronized
    fun load() {
        if (loaded) return
        loaded = true
        byId.clear()
        byDigest.clear()
        folders.clear()
        val files = dir.listFiles()?.toList().orEmpty()
        readFolders()
        val sidecars = files.filter { it.extension == META_EXTENSION }
        val known = sidecars.mapNotNull { sidecar ->
            val id = sidecar.name.removeSuffix(".$META_EXTENSION").toLongOrNull()
            val entry = if (id == null) null else read(sidecar, id)
            when {
                entry != null && entry.file.isFile -> {
                    byId[entry.id] = entry
                    byDigest[entry.digest] = entry
                    if (entry.folder != NO_FOLDER) folders.add(entry.folder)
                    entry.file
                }

                // Details without their picture.
                else -> {
                    sidecar.delete()
                    null
                }
            }
        }.toSet()
        // A picture without its details, or a half-written upload.
        files.filter { it !in known && it.extension != META_EXTENSION && it.name != FOLDERS_FILE }
            .forEach { it.delete() }
    }

    private fun ensureLoaded() = load()

    private fun remove(image: InputImage): Boolean {
        byId.remove(image.id)
        byDigest.remove(image.digest)
        File(dir, "${image.id}.$META_EXTENSION").delete()
        return image.file.delete()
    }

    // The entry is immutable and shared through both indexes, so filing a
    // picture elsewhere replaces it in both. Returns the entry as it is now.
    private fun refile(image: InputImage, folder: String): InputImage {
        val moved = image.copy(folder = folder)
        write(moved)
        byId[image.id] = moved
        if (byDigest[image.digest] === image) byDigest[image.digest] = moved
        return moved
    }

    private fun write(image: InputImage) {
        val meta = Properties()
        meta.setProperty("name", image.name)
        meta.setProperty("mime", image.mime)
        meta.setProperty("bytes", image.bytes.toString())
        meta.setProperty("width", image.width.toString())
        meta.setProperty("height", image.height.toString())
        meta.setProperty("created", image.createdAt.toString())
        meta.setProperty("digest", image.digest)
        if (image.folder != NO_FOLDER) meta.setProperty("folder", image.folder)
        replaceFile("${image.id}.$META_EXTENSION", StringWriter().also { meta.store(it, null) }.toString())
    }

    private fun read(meta: File, id: Long): InputImage? = try {
        val values = Properties().also { it.load(StringReader(meta.readText())) }
        val extension = if (values.getProperty("mime") == "image/png") "png" else "jpg"
        val image = InputImage(
            id = id,
            file = File(dir, "$id.$extension"),
            name = values.getProperty("name") ?: "image.$extension",
            mime = if (extension == "png") "image/png" else "image/jpeg",
            bytes = values.getProperty("bytes")?.toLongOrNull() ?: 0L,
            width = values.getProperty("width")?.toIntOrNull() ?: 0,
            height = values.getProperty("height")?.toIntOrNull() ?: 0,
            createdAt = values.getProperty("created")?.toLongOrNull() ?: 0L,
            digest = values.getProperty("digest") ?: "",
            folder = values.getProperty("folder")?.trim().orEmpty(),
        )
        if (image.bytes <= 0L || image.digest.isEmpty()) null else image
    } catch (_: Exception) {
        null
    }

    // One folder name per line; a name can never hold a line break.
    private fun readFolders() {
        val file = File(dir, FOLDERS_FILE)
        if (!file.isFile) return
        runCatching { file.readLines() }.getOrDefault(emptyList())
            .map(String::trim)
            .filter(String::isNotEmpty)
            .forEach(folders::add)
    }

    private fun writeFolders() = replaceFile(FOLDERS_FILE, folders.joinToString("\n", postfix = "\n"))

    /** Writes [text] to the named file in the library, or not at all. */
    private fun replaceFile(name: String, text: String) {
        // A folder can be made before the first picture gives the library a directory.
        dir.mkdirs()
        val target = File(dir, name)
        val partial = File(dir, "$name.part")
        partial.writeText(text)
        try {
            // The move replaces a file that is already there, on any file system.
            Files.move(
                partial.toPath(),
                target.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (e: IOException) {
            partial.delete()
            throw e
        }
    }

    private fun full() = InputLibraryException(507, "参考图库已满，请先删除一些图片")

    private fun unsupported() = InputLibraryException(415, "仅支持 PNG 或 JPEG 图片")

    private fun missingFolder() = InputLibraryException(404, "文件夹不存在")

    companion object {
        /** Same per-picture limit as a task upload. */
        const val MAX_IMAGE_BYTES = 32L * 1024 * 1024

        // The library as a whole is bounded so it cannot quietly fill the device.
        const val MAX_LIBRARY_BYTES = 2L * 1024 * 1024 * 1024

        /** Pictures outside every folder; the empty string, so old sidecars mean the same. */
        const val NO_FOLDER = ""

        /** An instance with the usual limits; [dir] is the library's folder. */
        fun inDirectory(dir: File): InputLibrary = InputLibrary(dir, MAX_IMAGE_BYTES, MAX_LIBRARY_BYTES)

        private const val META_EXTENSION = "meta"
        private const val FOLDERS_FILE = "folders.txt"
        private const val MAX_NAME_LENGTH = 120
        private const val MAX_FOLDER_LENGTH = 60

        // Less than this cannot be a decodable image, whatever the header said.
        private const val MIN_IMAGE_BYTES = 64
        private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        private val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())

        /** A folder name as stored, or [NO_FOLDER] for an absent or blank one. */
        private fun folderOrNone(name: String?): String = if (name.isNullOrBlank()) NO_FOLDER else cleanFolder(name)

        /** A folder name as stored: trimmed, short and on one line. */
        private fun cleanFolder(name: String): String {
            val cleaned = name.trim()
            if (cleaned.isEmpty()) throw InputLibraryException(400, "请输入文件夹名称")
            if (cleaned.any(Char::isISOControl)) throw InputLibraryException(400, "文件夹名称不能包含换行或控制字符")
            if (cleaned.length > MAX_FOLDER_LENGTH) {
                throw InputLibraryException(400, "文件夹名称最多 $MAX_FOLDER_LENGTH 个字符")
            }
            return cleaned
        }

        /** A file name without path separators or control characters. */
        private fun cleanName(name: String, extension: String): String {
            val cleaned = name.map { ch -> if (ch.isISOControl() || ch == '/' || ch == '\\') '_' else ch }
                .joinToString("")
                .trim()
                .trim('.', ' ')
                .take(MAX_NAME_LENGTH)
                .trim()
            return cleaned.ifEmpty { "image.$extension" }
        }

        private fun sniff(file: File): Pair<String, String>? = FileInputStream(file).use { input ->
            val head = ByteArray(8)
            var filled = 0
            while (filled < head.size) {
                val count = input.read(head, filled, head.size - filled)
                if (count < 0) break
                filled += count
            }
            when {
                filled >= PNG_SIGNATURE.size && PNG_SIGNATURE.indices.all { head[it] == PNG_SIGNATURE[it] } ->
                    "image/png" to "png"

                filled >= JPEG_SIGNATURE.size && JPEG_SIGNATURE.indices.all { head[it] == JPEG_SIGNATURE[it] } ->
                    "image/jpeg" to "jpg"

                else -> null
            }
        }
    }
}
