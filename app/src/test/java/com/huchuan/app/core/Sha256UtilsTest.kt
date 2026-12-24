package com.huchuan.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Sha256UtilsTest {
    @Test
    fun computesKnownDigestsForEmptyAndText() {
        assertEquals(
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            Sha256Utils.sha256Hex(ByteArray(0)),
        )
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            Sha256Utils.sha256Hex("abc".toByteArray(Charsets.UTF_8)),
        )
    }

    @Test
    fun verifiesCaseInsensitivelyAndSkipsBlankExpected() {
        val actual = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        assertTrue(Sha256Utils.verify(actual.uppercase(), actual))
        assertTrue(Sha256Utils.verify(null, actual))
        assertTrue(Sha256Utils.verify("  ", actual))
        assertFalse(Sha256Utils.verify("0000", actual))
    }
}
