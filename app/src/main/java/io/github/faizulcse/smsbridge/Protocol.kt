package io.github.faizulcse.smsbridge

import java.util.UUID

/** The SMS Bridge BLE protocol (see PROTOCOL.md). Any change here changes every client. */
object Protocol {
    /** Bumped only for changes old clients cannot read. New JSON fields do not bump it. */
    const val VERSION = 1

    val SERVICE: UUID = UUID.fromString("184f1a5b-8e3a-49b2-8e9c-1ad5106638aa")
    /** Notify: one JSON line per SMS, split over as many notifications as the MTU needs. */
    val SMS_CHARACTERISTIC: UUID = UUID.fromString("184f1a5b-8e3a-49b2-8e9c-1ad5106638ab")
    /** Read: {"app":"sms-bridge","version":"1.0.0","protocol":1,"device":"…"}. */
    val INFO_CHARACTERISTIC: UUID = UUID.fromString("184f1a5b-8e3a-49b2-8e9c-1ad5106638ac")
    val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    const val MAX_FROM = 100
    const val MAX_BODY = 2000

    /** One SMS as a JSON line ending in \n. `from` and `body` are cut to the limits clients expect. */
    fun smsLine(from: String, body: String, at: Long): String {
        val sender = clip(from.trim(), MAX_FROM).ifEmpty { "unknown" }
        return "{\"from\":${quote(sender)},\"body\":${quote(clip(body, MAX_BODY))},\"at\":$at}\n"
    }

    fun info(version: String, device: String): String =
        "{\"app\":\"sms-bridge\",\"version\":${quote(version)},\"protocol\":$VERSION,\"device\":${quote(device)}}"

    // --- Wi-Fi (PROTOCOL.md, Wi-Fi): JSON lines with a "type", over TLS ---------------------------------------------

    /** mDNS service type the phone announces. */
    const val WIFI_SERVICE_TYPE = "_smsbridge._tcp"
    /** The longest line a computer may send; longer ones close the link. */
    const val WIFI_MAX_LINE = 4096

    fun wifiSms(from: String, body: String, at: Long): String = "{\"type\":\"sms\"," + smsLine(from, body, at).substring(1)

    fun wifiInfo(version: String, device: String, approved: Boolean): String =
        "{\"type\":\"info\"," + info(version, device).substring(1).dropLast(1) + ",\"approved\":$approved}\n"

    fun wifiPaired(id: String, token: String): String = "{\"type\":\"paired\",\"id\":${quote(id)},\"token\":${quote(token)}}\n"

    fun wifiError(code: String): String = "{\"type\":\"error\",\"code\":${quote(code)}}\n"

    const val WIFI_PING = "{\"type\":\"ping\"}\n"
    const val WIFI_PONG = "{\"type\":\"pong\"}\n"

    /** The first [max] UTF-16 units of [s] (as JavaScript's slice counts), never half of a surrogate pair. */
    fun clip(s: String, max: Int): String {
        if (s.length <= max) return s
        val end = if (Character.isHighSurrogate(s[max - 1])) max - 1 else max
        return s.substring(0, end)
    }

    fun quote(s: String): String = buildString(s.length + 2) {
        append('"')
        for (c in s) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                ' ' -> append("\\u2028")
                ' ' -> append("\\u2029")
                else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
            }
        }
        append('"')
    }
}
