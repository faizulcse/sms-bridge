package io.github.faizulcse.smsbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsTest {
    private val now = 1_765_700_000_000L

    @Test fun joinsPartsBySender() {
        val out = SmsJoiner.join(
            listOf(SmsPart("Bank", "Your code ", now - 1000), SmsPart("Bank", "is 482913", now), SmsPart("Shop", "Hi", now)),
            now,
        )
        assertEquals(listOf(Sms("Bank", "Your code is 482913", now - 1000), Sms("Shop", "Hi", now)), out)
    }

    @Test fun replacesAWrongClock() {
        assertEquals(now, SmsJoiner.join(listOf(SmsPart("A", "x", now - 3_600_000)), now).single().at)
        assertEquals(now, SmsJoiner.join(listOf(SmsPart(null, null, 0)), now).single().at)
        assertEquals("unknown", SmsJoiner.join(listOf(SmsPart(null, null, 0)), now).single().from)
    }

    @Test fun filterDefaultPassesAll() = assertTrue(SmsFilter().accepts("x", "hello"))

    @Test fun filterBySender() {
        val f = SmsFilter(senders = " mybank , GOOGLE ")
        assertTrue(f.accepts("MyBank-OTP", "hi"))
        assertTrue(f.accepts("Google", "hi"))
        assertFalse(f.accepts("Shop", "hi"))
    }

    @Test fun filterByCode() {
        val f = SmsFilter(codesOnly = true)
        assertTrue(f.accepts("x", "code 4829"))
        assertTrue(f.accepts("x", "G-12345678 is your code"))
        assertFalse(f.accepts("x", "call 123"))
        assertFalse(f.accepts("x", "call 0123456789"))
        assertTrue(f.accepts("x", "কোড 482913"))
    }

    @Test fun backlogKeepsTwoMinutesAndTwenty() {
        val b = Backlog()
        repeat(25) { b.add(Sms("s", "$it", now), now) }
        assertEquals(20, b.size)
        assertEquals("5", b.drain(now).first().body)
        b.add(Sms("s", "old", now), now)
        b.add(Sms("s", "new", now + 100_000), now + 100_000)
        assertEquals(listOf("new"), b.drain(now + 130_000).map { it.body })
    }
}
