package io.github.faizulcse.smsbridge

import kotlin.math.abs

data class Sms(val from: String, val body: String, val at: Long)

/** One part of an incoming SMS, as the platform hands it over. */
data class SmsPart(val from: String?, val body: String?, val at: Long)

object SmsJoiner {
    private const val FIVE_MINUTES = 5 * 60 * 1000L

    /**
     * Joins the parts of multipart messages by sender, in the order they came. The time is the first part's, or
     * [now] when that is more than 5 minutes off (a wrong service-centre clock).
     */
    fun join(parts: List<SmsPart>, now: Long): List<Sms> {
        val bySender = LinkedHashMap<String, Pair<StringBuilder, Long>>()
        for (p in parts) {
            val from = p.from?.trim().orEmpty().ifEmpty { "unknown" }
            val entry = bySender.getOrPut(from) { StringBuilder() to p.at }
            entry.first.append(p.body.orEmpty())
        }
        return bySender.map { (from, v) ->
            val at = if (v.second <= 0 || abs(v.second - now) > FIVE_MINUTES) now else v.second
            Sms(from, v.first.toString(), at)
        }
    }
}

/** Which SMS are passed on. The default passes every SMS. */
data class SmsFilter(val senders: String = "", val codesOnly: Boolean = false) {
    val senderList: List<String>
        get() = senders.split(',').map { it.trim() }.filter { it.isNotEmpty() }

    fun accepts(from: String, body: String): Boolean {
        val list = senderList
        if (list.isNotEmpty() && list.none { from.contains(it, ignoreCase = true) }) return false
        if (codesOnly && !CODE.containsMatchIn(body)) return false
        return true
    }

    companion object {
        /** A 4–8 digit number standing on its own. */
        val CODE = Regex("(?<!\\d)\\d{4,8}(?!\\d)")
    }
}

/** SMS that came while no approved computer listened: kept for 2 minutes, at most 20. */
class Backlog(private val keepMs: Long = 2 * 60 * 1000L, private val max: Int = 20) {
    private val items = ArrayDeque<Sms>()
    private val added = ArrayDeque<Long>()

    val size: Int get() = items.size

    fun add(sms: Sms, now: Long) {
        prune(now)
        items.addLast(sms)
        added.addLast(now)
        while (items.size > max) {
            items.removeFirst()
            added.removeFirst()
        }
    }

    /** Everything still fresh, oldest first; the backlog is then empty. */
    fun drain(now: Long): List<Sms> {
        prune(now)
        val out = items.toList()
        items.clear()
        added.clear()
        return out
    }

    /** Drops what is too old; returns how many were dropped. */
    fun prune(now: Long): Int {
        var n = 0
        while (added.isNotEmpty() && now - added.first() > keepMs) {
            items.removeFirst()
            added.removeFirst()
            n++
        }
        return n
    }

    fun clear() {
        items.clear()
        added.clear()
    }
}
