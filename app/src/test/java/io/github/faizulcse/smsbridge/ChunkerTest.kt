package io.github.faizulcse.smsbridge

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkerTest {
    private fun roundTrip(text: String, max: Int) {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val chunks = Chunker.split(bytes, max)
        chunks.forEach {
            assertTrue(it.size <= max)
            assertTrue(it.isNotEmpty())
            // Each chunk decodes on its own: no character was cut.
            assertArrayEquals(it, String(it, Charsets.UTF_8).toByteArray(Charsets.UTF_8))
        }
        assertEquals(text, chunks.joinToString("") { String(it, Charsets.UTF_8) })
    }

    @Test fun ascii() = roundTrip(Protocol.smsLine("Bank", "x".repeat(2000), 1), 20)
    @Test fun emoji() = roundTrip("😀🎉👍🏽".repeat(300), 20)
    @Test fun bangla() = roundTrip("আপনার কোড ৪৮২৯১৩ ".repeat(100), 20)
    @Test fun bigMtu() = roundTrip("আপনার 😀 code 482913 ".repeat(100), 182)
    @Test fun exactFit() = assertEquals(2, Chunker.split(ByteArray(40) { 'a'.code.toByte() }, 20).size)
    @Test fun empty() = assertEquals(0, Chunker.split(ByteArray(0), 20).size)
    @Test fun payloadSize() {
        assertEquals(20, Chunker.payloadSize(23))
        assertEquals(182, Chunker.payloadSize(185))
    }
}
