package io.github.faizulcse.smsbridge

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** A computer connected to the phone's GATT server. */
data class Client(
    val address: String,
    val name: String,
    val subscribed: Boolean = false,
    val approved: Boolean = false,
    val mtu: Int = 23,
)

data class Recent(val from: String, val at: Long, val status: String)

/** What became of one SMS sent over Bluetooth: names of the computers that got it, and (name, why) for the others. */
data class Delivery(val delivered: List<String>, val failed: List<Pair<String, String>>)

/** What became of a test SMS, for the dialog that sent it. */
sealed interface TestOutcome {
    data class Sent(val to: List<String>) : TestOutcome
    /** Some got it, some did not. */
    data class Partly(val to: List<String>, val failed: List<Pair<String, String>>) : TestOutcome
    /** No computer listening: kept in the backlog for when one connects. */
    data object Queued : TestOutcome
    data class Failed(val why: String) : TestOutcome
}

data class BridgeState(
    val running: Boolean = false,
    val bluetoothOn: Boolean = false,
    val advertising: Boolean = false,
    /** Why the bridge cannot run or advertise, in words for the user. */
    val problem: String? = null,
    val clients: List<Client> = emptyList(),
    /** Computers that subscribed and wait for "Send SMS to …?". */
    val asking: List<Client> = emptyList(),
    val recent: List<Recent> = emptyList(),
    val sent: Int = 0,
    val queued: Int = 0,
    val missedWhileStopped: Int = 0,
)

/** The bridge's state, shared by the service, the SMS receiver and the screen (one process). */
object Bridge {
    private val _state = MutableStateFlow(BridgeState())
    val state: StateFlow<BridgeState> = _state

    fun update(f: (BridgeState) -> BridgeState) = _state.update(f)

    fun addRecent(r: Recent) = update { it.copy(recent = (listOf(r) + it.recent).take(20)) }

    fun missed(from: String, at: Long) = update {
        it.copy(missedWhileStopped = it.missedWhileStopped + 1, recent = (listOf(Recent(from, at, "missed: bridge stopped")) + it.recent).take(20))
    }
}

/** What the user chose; kept between runs. Never any SMS text. */
class Prefs(context: Context) {
    private val p = context.getSharedPreferences("sms-bridge", Context.MODE_PRIVATE)

    var filter: SmsFilter
        get() = SmsFilter(p.getString("filterSenders", "") ?: "", p.getBoolean("filterCodes", false))
        set(v) = p.edit().putString("filterSenders", v.senders).putBoolean("filterCodes", v.codesOnly).apply()

    /** Subscribing needs an encrypted (paired) link. */
    var requirePairing: Boolean
        get() = p.getBoolean("requirePairing", false)
        set(v) = p.edit().putBoolean("requirePairing", v).apply()

    /** Should the bridge be running (restarted after the app is opened again). */
    var wanted: Boolean
        get() = p.getBoolean("wanted", false)
        set(v) = p.edit().putBoolean("wanted", v).apply()

    /** Approved computers: address → name. */
    val approved: Map<String, String>
        get() = p.getStringSet("approved", emptySet())!!.mapNotNull {
            val i = it.indexOf('|')
            if (i < 0) null else it.substring(0, i) to it.substring(i + 1)
        }.toMap()

    fun approve(address: String, name: String) =
        p.edit().putStringSet("approved", (approved + (address to name)).map { "${it.key}|${it.value}" }.toSet()).apply()

    fun forget(address: String) =
        p.edit().putStringSet("approved", (approved - address).map { "${it.key}|${it.value}" }.toSet()).apply()
}
