package io.github.faizulcse.smsbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test fun encodesOneLine() {
        assertEquals(
            "{\"from\":\"MyBank\",\"body\":\"Your login code is 482913\",\"at\":1765700000000}\n",
            Protocol.smsLine("MyBank", "Your login code is 482913", 1765700000000),
        )
    }

    @Test fun escapes() {
        val line = Protocol.smsLine("A\"B", "x\\y\nz\u0001\t", 1)
        assertEquals("{\"from\":\"A\\\"B\",\"body\":\"x\\\\y\\nz\\u0001\\t\",\"at\":1}\n", line)
        assertEquals(1, line.count { it == '\n' })
    }

    @Test fun cutsToLimits() {
        val line = Protocol.smsLine("s".repeat(150), "b".repeat(2500), 1)
        assertTrue(line.contains("\"" + "s".repeat(100) + "\""))
        assertTrue(line.contains("\"" + "b".repeat(2000) + "\""))
    }

    @Test fun emptySenderBecomesUnknown() {
        assertTrue(Protocol.smsLine("  ", "hi", 1).startsWith("{\"from\":\"unknown\""))
    }

    @Test fun clipKeepsSurrogatePairsWhole() {
        val s = "a".repeat(99) + "😀"
        assertEquals("a".repeat(99), Protocol.clip(s, 100))
        assertEquals(s, Protocol.clip(s, 101))
    }

    @Test fun info() {
        assertEquals(
            "{\"app\":\"sms-bridge\",\"version\":\"1.0.0\",\"protocol\":1,\"device\":\"Redmi Note 11\"}",
            Protocol.info("1.0.0", "Redmi Note 11"),
        )
    }
}
