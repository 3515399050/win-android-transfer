package com.huchuan.app.remote

import com.huchuan.app.core.Sha256Utils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class RemoteProtocolTest {
    @Test
    fun fileTagMatchesSha256PrefixGoldenVector() {
        val expected = Sha256Utils.sha256Hex("file-1".toByteArray(Charsets.UTF_8)).substring(0, 16)
        assertEquals(expected, RemoteProtocol.fileTagFromId("file-1"))
    }

    @Test
    fun chunkFrameRoundTripsLargeOffsetsAndPayloads() {
        val tag = RemoteProtocol.fileTagFromId("video-4k")
        val payload = byteArrayOf(0, 1, 2, -1, -128)
        val offset = 5_000_000_000L

        val frame = RemoteProtocol.encodeChunkFrame(tag, offset, payload)
        assertEquals(RemoteProtocol.FRAME_HEADER_SIZE + payload.size, frame.size)

        val decoded = RemoteProtocol.decodeChunkFrame(frame)
        assertEquals(tag, decoded.fileTagHex)
        assertEquals(offset, decoded.offset)
        assertArrayEquals(payload, decoded.payload)
    }

    @Test(expected = IllegalArgumentException::class)
    fun decodeRejectsShortFrame() {
        RemoteProtocol.decodeChunkFrame(ByteArray(15))
    }

    @Test
    fun normalizesServerWsAndShareUrls() {
        assertEquals("wss://transfer.example.com/ws", RemoteProtocol.normalizeServerWsUrl("https://transfer.example.com/"))
        assertEquals("wss://transfer.example.com/ws", RemoteProtocol.normalizeServerWsUrl("transfer.example.com"))
        assertEquals("ws://127.0.0.1:8787/ws", RemoteProtocol.normalizeServerWsUrl("http://127.0.0.1:8787"))
        assertEquals("wss://transfer.example.com/ws", RemoteProtocol.normalizeServerWsUrl("wss://transfer.example.com/ws"))
        assertEquals(
            "https://transfer.example.com/?room=123456",
            RemoteProtocol.buildShareRoomUrl("wss://transfer.example.com/ws", "123456"),
        )
        assertEquals("http://8.137.99.122:8787", RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL)
        assertEquals(
            "ws://8.137.99.122:8787/ws",
            RemoteProtocol.normalizeServerWsUrl(RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL),
        )
        assertEquals(
            "http://8.137.99.122:8787/?room=123456",
            RemoteProtocol.buildShareRoomUrl(RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL, "123456"),
        )
    }
}
