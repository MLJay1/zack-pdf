package dev.pdfviewer

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Needs the files from tools/make_parser_pdfs.py. The extracted files are checked by tools/check_extracted.py. */
class PdfFileTest {
    private val dir = File("build/parser-pdfs")

    private fun open(file: File) = RandomAccessFile(file, "r").use {
        PdfFile(it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()))
    }

    private val readable = listOf("plain", "objstm", "linear", "linear_objstm", "junk_before", "broken_index", "broken_objstm", "updated")

    @Test fun findsPagesInEveryStructure() = readable.forEach { assertEquals(it, 12, open(File(dir, "$it.pdf")).pages.size) }

    @Test fun readsTableOfContents() = readable.forEach { name ->
        val items = open(File(dir, "$name.pdf")).outline().map { Triple(it.title, it.level, it.page) }
        assertEquals(name, listOf(Triple("Intro (one)", 0, 0), Triple("Größe 中文 – test", 1, 2), Triple("Deep \\ slash", 2, 3), Triple("End", 0, 11)), items)
    }

    @Test fun copiesPages() = readable.forEach { name ->
        File(dir, "out").mkdirs()
        File(dir, "out/$name.pdf").outputStream().use { open(File(dir, "$name.pdf")).writePages(listOf(1, 3, 4, 7), it) }
        assertEquals(name, 4, open(File(dir, "out/$name.pdf")).pages.size)
    }

    @Test fun recognisesProtectedFiles() {
        val file = open(File(dir, "protected.pdf"))
        assertTrue(file.isProtected)
        assertFalse(file.hasOutline)
    }

    @Test fun knowsPageSizes() = readable.forEach { name ->
        val file = open(File(dir, "$name.pdf"))
        // Even pages are landscape; page 5 (index 4) is landscape turned by 90 degrees.
        val expected = (0 until 12).map { if (it % 2 == 1 || it == 4) 595 to 842 else 842 to 595 }
        assertEquals(name, expected, (0 until 12).map(file::pageSize))
    }

    @Test fun writesPageRanges() {
        assertEquals("1-3, 5", PdfFile.formatPages(listOf(0, 1, 2, 4)))
        assertEquals("7", PdfFile.formatPages(listOf(6)))
    }

    @Test fun readsPageRanges() {
        assertEquals(listOf(0, 1, 2, 4), PdfFile.parsePages("1-3, 5", 10))
        assertEquals(listOf(7, 8, 9), PdfFile.parsePages("8-", 10))
        assertEquals(listOf(0, 1), PdfFile.parsePages("-2", 10))
        assertEquals(listOf(1, 2), PdfFile.parsePages("3,2,2", 10))
        listOf("", "0", "11", "5-3", "a", "1-2-3", "1-11").forEach { assertNull(it, PdfFile.parsePages(it, 10)) }
    }
}
