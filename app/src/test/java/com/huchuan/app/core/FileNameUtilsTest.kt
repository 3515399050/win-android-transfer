package com.huchuan.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNameUtilsTest {
    @Test
    fun sanitizeRemovesPathsAndForbiddenChars() {
        assertEquals("secret.txt", FileNameUtils.sanitize("../../etc/secret.txt"))
        assertEquals("foo.bar", FileNameUtils.sanitize("C:\\Users\\a\\foo.bar"))
        assertEquals("a_b_c_d_e_f_g_.txt", FileNameUtils.sanitize("a:b*c?d\"e<f>g|.txt"))
        assertEquals("unnamed_file", FileNameUtils.sanitize("   ..  "))
        assertEquals("unnamed_file", FileNameUtils.sanitize(""))
        assertEquals("report", FileNameUtils.sanitize("report... "))
    }

    @Test
    fun sanitizePrefixesWindowsReservedNames() {
        assertEquals("_CON.txt", FileNameUtils.sanitize("CON.txt"))
        assertEquals("_nul", FileNameUtils.sanitize("nul"))
        assertEquals("_COM1.log", FileNameUtils.sanitize("COM1.log"))
    }

    @Test
    fun sanitizeTruncatesLongNamePreservingExtension() {
        val longName = "a".repeat(250) + ".pdf"
        val result = FileNameUtils.sanitize(longName)
        assertTrue(result.length <= 180)
        assertTrue(result.endsWith(".pdf"))
    }

    @Test
    fun deduplicateAppendsIncrementingCounterCaseInsensitively() {
        val existing = setOf("photo.jpg", "Photo (1).jpg")
        assertEquals("photo (2).jpg", FileNameUtils.deduplicate("photo.jpg", existing))
        assertEquals("other.jpg", FileNameUtils.deduplicate("other.jpg", existing))
        assertEquals("README (1)", FileNameUtils.deduplicate("README", setOf("readme")))
    }

    @Test
    fun contentDispositionEncodesUtf8Safely() {
        val header = FileNameUtils.contentDisposition("测试 文件;\"1\".txt")
        assertTrue(header.startsWith("attachment; filename=\""))
        assertTrue(header.contains("filename*=UTF-8''"))
        assertTrue(header.contains("%E6%B5%8B%E8%AF%95%20%E6%96%87%E4%BB%B6"))
    }
}
