package io.github.xororz.localdream.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelConversionTest {
    @Test
    fun flatZipCopiesFilesUnderTheirBaseNameAndSkipsTheRest() {
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(ZipEntry("empty/"))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("a/model.bin"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("__MACOSX/._model.bin"))
            zip.write(byteArrayOf(9))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry(".hidden"))
            zip.write(byteArrayOf(8))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("b/weights.bin"))
            zip.write(byteArrayOf(4, 5))
            zip.closeEntry()
        }
        val target = Files.createTempDirectory("flat-zip").toFile()
        try {
            var reported = 0L
            val total = extractFlatZip(ByteArrayInputStream(archive.toByteArray()), target) { reported += it }

            assertEquals(5L, total)
            assertEquals(5L, reported)
            val names = target.listFiles()!!.map { it.name }.sorted()
            assertEquals(listOf("model.bin", "weights.bin"), names)
            assertEquals(3L, File(target, "model.bin").length())
        } finally {
            target.deleteRecursively()
        }
    }

    @Test
    fun anArchiveWithOnlySkippedEntriesWritesNothing() {
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            zip.putNextEntry(ZipEntry("__MACOSX/._x"))
            zip.write(byteArrayOf(9))
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("folder/"))
            zip.closeEntry()
        }
        val target = Files.createTempDirectory("flat-zip-empty").toFile()
        try {
            assertEquals(0L, extractFlatZip(ByteArrayInputStream(archive.toByteArray()), target))
            assertTrue(target.listFiles()!!.isEmpty())
        } finally {
            target.deleteRecursively()
        }
    }
}

class HistoryPagingTest {
    @Test
    fun aPageQueryIsTheListQueryWithALimitAndOffset() {
        val filter = HistoryFilter(promptSubstring = "cat", modelIds = setOf("a", "b"))
        val all = filter.toSqlQuery().sql
        val page = filter.toPageQuery(60, 120).sql

        assertTrue(page.startsWith(all.substringBefore(" ORDER BY")))
        assertTrue(page.trim().endsWith("LIMIT 60 OFFSET 120"))
        assertFalse(all.contains("LIMIT"))
        assertFalse(filter.toCountQuery().sql.contains("ORDER BY"))
    }
}
