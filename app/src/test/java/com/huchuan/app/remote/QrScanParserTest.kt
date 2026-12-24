package com.huchuan.app.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QrScanParserTest {
    @Test
    fun parsesHttpAndHttpsRoomUrls() {
        val httpTarget = QrScanParser.parse("http://8.137.99.122:8787/?room=123456")
        assertEquals(
            ScannedQrTarget.SignalingRoom("http://8.137.99.122:8787", "123456"),
            httpTarget,
        )

        val httpsTarget = QrScanParser.parse("https://transfer.example.com/?mode=remote&room=654%20321")
        assertEquals(
            ScannedQrTarget.SignalingRoom("https://transfer.example.com", "654321"),
            httpsTarget,
        )
    }

    @Test
    fun parsesCustomHuchuanPairUri() {
        val target = QrScanParser.parse("huchuan://pair?server=http%3A%2F%2F8.137.99.122%3A8787%2F&room=112233")
        assertEquals(
            ScannedQrTarget.SignalingRoom("http://8.137.99.122:8787", "112233"),
            target,
        )
    }

    @Test
    fun parsesBindQrHttpAndCustomUri() {
        val key = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
        assertEquals(
            ScannedQrTarget.BindComputer("http://8.137.99.122:8787", key),
            QrScanParser.parse("http://8.137.99.122:8787/?bind=$key"),
        )
        assertEquals(
            ScannedQrTarget.BindComputer("http://8.137.99.122:8787", key),
            QrScanParser.parse("huchuan://bind?server=http%3A%2F%2F8.137.99.122%3A8787%2F&key=$key"),
        )
        assertTrue(QrScanParser.parse("http://8.137.99.122:8787/?bind=short") is ScannedQrTarget.Invalid)
    }

    @Test
    fun rejectsInvalidQrPayloads() {
        assertTrue(QrScanParser.parse("") is ScannedQrTarget.Invalid)
        assertTrue(QrScanParser.parse("http://8.137.99.122:8787/?room=12") is ScannedQrTarget.Invalid)
        assertTrue(QrScanParser.parse("http://8.137.99.122:8787/") is ScannedQrTarget.Invalid)
        assertTrue(QrScanParser.parse("huchuan://pair?server=ftp://bad&room=123456") is ScannedQrTarget.Invalid)
        assertTrue(QrScanParser.parse("javascript:alert(1)") is ScannedQrTarget.Invalid)
    }
}
