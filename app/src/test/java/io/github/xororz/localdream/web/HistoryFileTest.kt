package io.github.xororz.localdream.web

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HistoryFileTest {
    private fun layout(): Pair<java.io.File, java.io.File> {
        val files = Files.createTempDirectory("files").toFile()
        val image = java.io.File(files, "history/model/1.png")
        image.parentFile!!.mkdirs()
        image.writeBytes(byteArrayOf(1, 2, 3))
        java.io.File(files, "app_prefs.xml").writeText("secret")
        return files to image
    }

    @Test
    fun aRowPathResolvesInsideTheHistoryFolder() {
        val (files, image) = layout()
        try {
            assertEquals(image.canonicalFile, resolveHistoryFile(files, "history/model/1.png"))
            assertNull(resolveHistoryFile(files, "history/model/missing.png"))
        } finally {
            files.deleteRecursively()
        }
    }

    @Test
    fun aModelIdCannotLeadOutsideTheHistoryFolder() {
        val (files, _) = layout()
        try {
            assertNull(resolveHistoryFile(files, "history/../app_prefs.xml"))
            assertNull(resolveHistoryFile(files, "app_prefs.xml"))
            assertNull(resolveHistoryFile(files, "historyx/model/1.png"))
        } finally {
            files.deleteRecursively()
        }
    }
}
