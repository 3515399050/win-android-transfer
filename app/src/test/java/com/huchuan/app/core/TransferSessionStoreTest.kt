package com.huchuan.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class TransferSessionStoreTest {
    @Test
    fun tracksMessagesFilesProgressCompletionAndClear() {
        val store = TransferSessionStore(deviceName = "Pixel", clockMs = { 1234L })
        val msg = store.addMessage(Direction.PC_TO_PHONE, "hello")
        assertEquals(1, store.snapshot.value.messages.size)
        assertEquals("hello", msg.content)

        val outgoing = store.registerOutgoingFile(
            name = "a/b/demo.txt",
            mimeType = "text/plain",
            sizeBytes = 5L,
            sha256 = "abc",
            source = OutgoingFileSource { ByteArrayInputStream("hello".toByteArray()) },
        )
        assertEquals("demo.txt", outgoing.name)
        assertNotNull(store.getOutgoingSource(outgoing.id))

        store.updateProgress(outgoing.id, 3L, 100L)
        assertEquals(TransferStatus.TRANSFERRING, store.getFile(outgoing.id)?.status)
        assertEquals(3L, store.getFile(outgoing.id)?.transferredBytes)

        store.completeFile(outgoing.id, sha256 = "verified")
        assertEquals(TransferStatus.COMPLETED, store.getFile(outgoing.id)?.status)
        assertEquals(5L, store.getFile(outgoing.id)?.transferredBytes)

        store.clear()
        assertTrue(store.snapshot.value.messages.isEmpty())
        assertTrue(store.snapshot.value.files.isEmpty())
        assertNull(store.getOutgoingSource(outgoing.id))
    }

    @Test
    fun cancelTransferMarksCancelledAndInvokesCallback() {
        val store = TransferSessionStore(deviceName = "Pixel")
        val record = store.registerIncomingFile("t1", "video.mp4", "video/mp4", 1024L)
        var callbackCalled = false
        val flag = store.registerActiveTransfer(record.id) { callbackCalled = true }

        assertTrue(store.cancelTransfer(record.id))
        assertTrue(flag.get())
        assertTrue(callbackCalled)
        assertEquals(TransferStatus.CANCELLED, store.getFile(record.id)?.status)

        // Completed after cancellation must not overwrite cancelled state
        store.completeFile(record.id)
        assertEquals(TransferStatus.CANCELLED, store.getFile(record.id)?.status)
    }
}
