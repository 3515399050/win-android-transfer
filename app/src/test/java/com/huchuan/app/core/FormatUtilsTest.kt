package com.huchuan.app.core

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatUtilsTest {
    @Test
    fun formatsBytesSpeedAndPin() {
        assertEquals("0 B", FormatUtils.formatBytes(0))
        assertEquals("512 B", FormatUtils.formatBytes(512))
        assertEquals("1.0 KB", FormatUtils.formatBytes(1024))
        assertEquals("2.5 MB", FormatUtils.formatBytes((2.5 * 1024 * 1024).toLong()))
        assertEquals("", FormatUtils.formatSpeed(0))
        assertEquals("1.5 MB/s", FormatUtils.formatSpeed((1.5 * 1024 * 1024).toLong()))
        assertEquals("123 456", FormatUtils.formatPin("123456"))
    }
}
