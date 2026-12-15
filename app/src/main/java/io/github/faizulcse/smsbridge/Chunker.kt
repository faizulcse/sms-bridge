package io.github.faizulcse.smsbridge

/** Splits UTF-8 bytes into notifications of at most [max] bytes, only between characters. */
object Chunker {
    /** ATT header: a notification carries MTU − 3 bytes. */
    fun payloadSize(mtu: Int): Int = (mtu - 3).coerceAtLeast(20)

    fun split(bytes: ByteArray, max: Int): List<ByteArray> {
        require(max >= 4) { "a chunk must hold any one UTF-8 character" }
        val out = ArrayList<ByteArray>(bytes.size / max + 1)
        var start = 0
        while (start < bytes.size) {
            var end = minOf(start + max, bytes.size)
            // Step back over continuation bytes (10xxxxxx) so a character is never cut.
            while (end < bytes.size && end > start && (bytes[end].toInt() and 0xC0) == 0x80) end--
            out += bytes.copyOfRange(start, end)
            start = end
        }
        return out
    }
}
