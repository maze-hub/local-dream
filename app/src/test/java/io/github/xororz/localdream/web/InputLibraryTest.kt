package io.github.xororz.localdream.web

import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class InputLibraryTest {
    private var dir: File? = null
    private var nextId = 1L
    private var now = 1_000L

    private fun library(maxImage: Long = 1_000L, maxTotal: Long = 10_000L) = InputLibrary(
        dir!!,
        maxImage,
        maxTotal,
        newId = { nextId++ },
        clock = { now },
    )

    private val LINE_BREAK = 10.toChar()

    private fun png(size: Int, fill: Int = 0): ByteArray = ByteArray(size).also {
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(it)
        for (index in 8 until size) it[index] = fill.toByte()
    }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("inputs").toFile()
    }

    @After
    fun tearDown() {
        dir?.deleteRecursively()
    }

    private fun add(
        library: InputLibrary,
        bytes: ByteArray,
        name: String = "picture.png",
        declared: Long = -1L,
        folder: String = InputLibrary.NO_FOLDER,
    ): Added = library.add(declared, ByteArrayInputStream(bytes), name, folder = folder)

    @Test
    fun keepsAPictureAndSurvivesARestart() {
        val first = add(library(), png(100), "照片 1.png")
        assertFalse(first.existed)
        val image = first.image
        assertEquals("照片 1.png", image.name)
        assertEquals("image/png", image.mime)
        assertEquals(100L, image.bytes)
        assertTrue(image.file.isFile)
        assertEquals(image.file.readBytes().toList(), png(100).toList())

        // A new instance reads the same directory without being told anything.
        val reloaded = library().list()
        assertEquals(listOf(image.id), reloaded.map { it.id })
        assertEquals("照片 1.png", reloaded[0].name)
        assertEquals(100L, reloaded[0].bytes)
    }

    @Test
    fun theSameContentIsKeptOnce() {
        val library = library()
        val first = add(library, png(100, 1))
        now += 5
        val again = add(library, png(100, 1), "another name.png")
        assertTrue(again.existed)
        assertEquals(first.image.id, again.image.id)
        assertEquals("picture.png", again.image.name)

        val other = add(library, png(100, 2))
        assertFalse(other.existed)
        assertNotEquals(first.image.id, other.image.id)
        assertEquals(2, library.list().size)
        assertEquals(200L, library.totalBytes())
    }

    @Test
    fun newestFirstAndDeletedPicturesStayDeleted() {
        val library = library()
        val a = add(library, png(100, 1)).image
        now += 10
        val b = add(library, png(100, 2)).image
        now += 10
        val c = add(library, png(100, 3)).image
        assertEquals(listOf(c.id, b.id, a.id), library.list().map { it.id })

        assertEquals(2, library.delete(listOf(b.id, c.id, 999_999L)))
        assertEquals(listOf(a.id), library.list().map { it.id })
        assertFalse(b.file.exists())
        assertFalse(File(dir, "${b.id}.meta").exists())
        assertEquals(null, library.get(b.id))
        assertEquals(1, library().list().size)
    }

    @Test
    fun refusesWhatIsNotAPictureAndWhatIsTooLarge() {
        val library = library(maxImage = 200)
        val notAnImage = ByteArray(100)
        notAnImage.fill(7)
        assertEquals(415, assertThrows(InputLibraryException::class.java) { add(library, notAnImage) }.code)
        assertEquals(415, assertThrows(InputLibraryException::class.java) { add(library, png(40)) }.code)
        assertEquals(413, assertThrows(InputLibraryException::class.java) { add(library, png(300)) }.code)
        assertEquals(413, assertThrows(InputLibraryException::class.java) { add(library, png(100), declared = 500) }.code)
        assertTrue(library.list().isEmpty())
        // A refused upload leaves nothing behind.
        assertTrue(dir!!.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun stopsAtTheTotalLimit() {
        val library = library(maxTotal = 250)
        add(library, png(100, 1))
        add(library, png(100, 2))
        assertEquals(507, assertThrows(InputLibraryException::class.java) { add(library, png(100, 3)) }.code)
        assertEquals(2, library.list().size)
        // The same picture again needs no room.
        assertTrue(add(library, png(100, 1)).existed)
    }

    @Test
    fun dropsWhatBelongsToNoEntry() {
        val library = library()
        val kept = add(library, png(100)).image
        Files.createFile(File(dir, "12345.part").toPath())
        Files.createFile(File(dir, "777.meta").toPath())
        Files.createFile(File(dir, "888.png").toPath())

        val after = library().list()
        assertEquals(listOf(kept.id), after.map { it.id })
        val names = dir!!.listFiles().orEmpty().map { it.name }.sorted()
        assertEquals(listOf("${kept.id}.meta", "${kept.id}.png"), names)
    }

    @Test
    fun namesLosePathSeparatorsAndNeverEndUpEmpty() {
        val library = library()
        assertEquals("a_b_c.png", add(library, png(100, 1), "a/b\\c.png").image.name)
        assertEquals("image.png", add(library, png(100, 2), "   ").image.name)
        assertEquals("photo.png", add(library, png(100, 3), "..photo.png.. ").image.name)
        assertEquals(120, add(library, png(100, 4), "x".repeat(400)).image.name.length)
        // A name can never name a file outside the library.
        val names = dir!!.listFiles().orEmpty().map { it.name }
        assertTrue(names.all { !it.contains('/') && !it.contains('\\') })
    }

    @Test
    fun picturesAreFiledInFoldersThatSurviveARestart() {
        val library = library()
        library.createFolder("人物")
        library.createFolder("风景")
        val portrait = add(library, png(100, 1), "a.png", folder = "人物").image
        val loose = add(library, png(100, 2), "b.png").image
        val scenery = add(library, png(100, 3), "c.png", folder = "风景").image
        assertEquals(listOf("人物", "风景"), library.folders())
        assertEquals(listOf(portrait.id), library.list("人物").map { it.id })
        assertEquals(listOf(loose.id), library.list(InputLibrary.NO_FOLDER).map { it.id })
        assertEquals(3, library.list().size)

        // An upload may name a folder that does not exist yet.
        val fresh = add(library, png(100, 4), "d.png", folder = " 新文件夹 ").image
        assertEquals("新文件夹", fresh.folder)
        assertEquals(listOf("人物", "风景", "新文件夹"), library.folders())

        assertEquals(2, library.move(listOf(loose.id, scenery.id, 999_999L), "人物"))
        assertEquals(listOf(scenery.id, loose.id, portrait.id), library.list("人物").map { it.id })
        // Already there: nothing moves.
        assertEquals(0, library.move(listOf(portrait.id), " 人物 "))

        // Renaming keeps a folder's pictures; deleting it leaves them unfiled.
        assertEquals(3, library.renameFolder("人物", "肖像"))
        assertEquals(listOf("风景", "新文件夹", "肖像"), library.folders())
        assertEquals(3, library.deleteFolder("肖像"))
        assertEquals(InputLibrary.NO_FOLDER, library.get(portrait.id)!!.folder)
        assertEquals(listOf("风景", "新文件夹"), library.folders())

        library.createFolder("空")
        val after = library()
        assertEquals(listOf("风景", "新文件夹", "空"), after.folders())
        assertEquals(InputLibrary.NO_FOLDER, after.get(scenery.id)!!.folder)
        assertEquals("新文件夹", after.get(fresh.id)!!.folder)
    }

    @Test
    fun folderNamesAndTargetsAreChecked() {
        val library = library()
        fun refused(action: () -> Unit) = assertThrows(InputLibraryException::class.java, action).code

        assertEquals(400, refused { library.createFolder("   ") })
        assertEquals(400, refused { library.createFolder("a" + LINE_BREAK + "b") })
        assertEquals(400, refused { library.createFolder("x".repeat(61)) })
        assertEquals(400, refused { add(library, png(100), folder = "x".repeat(61)) })
        assertEquals(404, refused { library.move(listOf(1L), "missing") })
        assertEquals(404, refused { library.renameFolder("missing", "other") })
        assertEquals(404, refused { library.deleteFolder("missing") })
        assertTrue(library.folders().isEmpty())
        assertTrue(library.list().isEmpty())

        library.createFolder("same")
        assertEquals(409, refused { library.createFolder("same") })
        // Renaming a folder to its own name is not a clash.
        assertEquals(0, library.renameFolder("same", " same "))
        assertEquals(listOf("same"), library.folders())
    }

    @Test
    fun aFolderStaysWhenItsLastPictureIsRemoved() {
        val library = library()
        val kept = add(library, png(100, 1), folder = "trips").image
        library.delete(listOf(kept.id))
        assertEquals(listOf("trips"), library.folders())
        assertEquals(listOf("trips"), library().folders())
    }

    @Test
    fun aKeptPictureDroppedIntoAFolderIsFiledThere() {
        val library = library()
        val kept = add(library, png(100, 1)).image
        // Sent to a folder: the same entry, now filed there.
        val intoFolder = add(library, png(100, 1), folder = "trips")
        assertTrue(intoFolder.existed && intoFolder.filed)
        assertEquals(kept.id, intoFolder.image.id)
        assertEquals("trips", library.get(kept.id)!!.folder)
        assertEquals(listOf(kept.id), library.list("trips").map { it.id })
        // Sent again to the same folder: nothing left to do.
        val again = add(library, png(100, 1), folder = "trips")
        assertTrue(again.existed && !again.filed)
        // Sent outside every folder: it is not pulled out of its folder.
        val loose = add(library, png(100, 1))
        assertTrue(loose.existed && !loose.filed)
        assertEquals("trips", library.get(kept.id)!!.folder)
        assertEquals(1, library.list().size)
        assertEquals("trips", library().get(kept.id)!!.folder)
    }
}
