package io.github.xororz.localdream.batch

import java.io.ByteArrayInputStream
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StagedImageStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64) { 1 }
    private val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte()) + ByteArray(64) { 2 }

    private fun store(maxImage: Long = 1024, maxTotal: Long = 4096) = StagedImageStore(folder.newFolder("staging"), maxImage, maxTotal)

    private fun files() = folder.root.walkTopDown().filter { it.isFile }.toList()

    @Test
    fun stagesPngAndJpegAndResolvesOnlyItsOwnIds() {
        val store = store()
        val first = store.stage(png.size.toLong(), ByteArrayInputStream(png))
        val second = store.stage(-1, ByteArrayInputStream(jpeg))

        assertEquals("image/png", first.mime)
        assertEquals(png.size.toLong(), first.bytes)
        assertTrue(first.file.name.endsWith(".png"))
        assertEquals("image/jpeg", second.mime)
        assertEquals(jpeg.size.toLong(), second.bytes)
        assertTrue(store.get(first.id)!!.file.isFile)
        assertNull(store.get("made-up-id"))
        // Nothing half-written is left next to the finished files.
        assertTrue(files().none { it.name.endsWith(".part") })
    }

    @Test
    fun refusesWhatIsNotAnImage() {
        val store = store()
        val error = assertThrows(StagedImageException::class.java) {
            store.stage(-1, ByteArrayInputStream("GIF89a.....".toByteArray() + ByteArray(64)))
        }
        assertEquals(415, error.code)
        assertTrue(files().none { it.name.endsWith(".part") })
        // A real header on a body too short to be a picture is refused as well.
        assertThrows(StagedImageException::class.java) {
            store.stage(-1, ByteArrayInputStream(png.copyOf(16)))
        }.let {
            assertEquals(415, it.code)
        }
    }

    @Test
    fun enforcesTheSizeLimits() {
        // One image at most 128 bytes, 130 for everything staged together.
        val store = store(maxImage = 128, maxTotal = 130)
        assertThrows(StagedImageException::class.java) { store.stage(129, ByteArrayInputStream(ByteArray(129))) }
            .let { assertEquals(413, it.code) }
        // The declared size is unknown here, so the limit applies while reading.
        val oversizedPng = png + ByteArray(200)
        assertThrows(StagedImageException::class.java) { store.stage(-1, ByteArrayInputStream(oversizedPng)) }
            .let { assertEquals(413, it.code) }
        assertTrue(files().isEmpty())

        store.stage(-1, ByteArrayInputStream(png))
        // The second picture would push the staged total over the budget.
        assertThrows(StagedImageException::class.java) { store.stage(jpeg.size.toLong(), ByteArrayInputStream(jpeg)) }
            .let { assertEquals(507, it.code) }
        assertEquals(1, files().size)
    }

    @Test
    fun keepOnlyAndClearRemoveTheFilesNobodyReferences() {
        val store = store(maxTotal = 1_000_000)
        val first = store.stage(-1, ByteArrayInputStream(png))
        val second = store.stage(-1, ByteArrayInputStream(jpeg))
        store.keepOnly(listOf(second.id))
        assertNull(store.get(first.id))
        assertFalse(first.file.exists())
        assertTrue(store.get(second.id)!!.file.exists())

        store.clear()
        assertNull(store.get(second.id))
        assertTrue(files().isEmpty())
    }

    @Test
    fun deleteLeftoversDropsWhatAnEarlierRunLeft() {
        val dir = folder.newFolder("staging")
        File(dir, "old.png").writeBytes(png)
        val store = StagedImageStore(dir, 1024, 4096)
        store.deleteLeftovers()
        assertTrue(files().isEmpty())
    }
}
