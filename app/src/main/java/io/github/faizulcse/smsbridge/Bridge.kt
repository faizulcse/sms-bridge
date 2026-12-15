package io.github.faizulcse.smsbridge

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** How computers reach the phone: Connect over on the screen. One at a time: Wi-Fi (the default) or Bluetooth. */
enum class Transport(val wifi: Boolean, val bluetooth: Boolean, val label: String) {
    WIFI(true, false, "Wi-Fi"),
    BLUETOOTH(false, true, "Bluetooth"),
}

/**
 * A computer connected to the phone, over Bluetooth (address: its Bluetooth address) or Wi-Fi (address: "wifi:<id>",
 * the id it got at pairing). [where]: how to tell it apart on the screen (Bluetooth address, or the IP it came from).
 */
data class Client(
    val address: String,
    val name: String,
    val subscribed: Boolean = false,
    val approved: Boolean = false,
    val mtu: Int = 23,
    val wifi: Boolean = false,
    val where: String = address,
)

/** Pairing over Wi-Fi in progress: the code to type on the computer, and until when it works. */
data class Pairing(val code: String, val until: Long)

/** A computer paired over Wi-Fi. Only a hash of its token is kept. */
data class WifiComputer(val id: String, val name: String, val tokenHash: String, val approved: Boolean)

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
    val transport: Transport = Transport.WIFI,
    /** Wi-Fi: listening; the address computers can type; whether the phone is on Wi-Fi at all. */
    val wifiListening: Boolean = false,
    val wifiAddress: String? = null,
    val onWifi: Boolean = false,
    /** The first 6 hex of the phone's key fingerprint, compared on the computer at pairing. */
    val checkCode: String? = null,
    val pairing: Pairing? = null,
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

    /** Connect over: Wi-Fi unless Bluetooth was chosen. An old "BOTH" (no longer offered) reads as Wi-Fi. */
    var connectOver: Transport
        get() = Transport.entries.find { it.name == p.getString("connectOver", null) } ?: Transport.WIFI
        set(v) = p.edit().putString("connectOver", v.name).apply()

    /** Computers paired over Wi-Fi. Stored as "id|approved|tokenHash|name". */
    val wifiComputers: List<WifiComputer>
        @Synchronized get() = p.getStringSet("wifiComputers", emptySet())!!.mapNotNull {
            val f = it.split('|', limit = 4)
            if (f.size < 4) null else WifiComputer(f[0], f[3], f[2], f[1] == "1")
        }.sortedBy { it.name.lowercase() }

    @Synchronized
    fun saveWifi(c: WifiComputer) {
        val rest = wifiComputers.filter { it.id != c.id } + c
        p.edit().putStringSet("wifiComputers", rest.map { "${it.id}|${if (it.approved) 1 else 0}|${it.tokenHash}|${it.name}" }.toSet()).apply()
    }

    @Synchronized
    fun forgetWifi(id: String) {
        val rest = wifiComputers.filter { it.id != id }
        p.edit().putStringSet("wifiComputers", rest.map { "${it.id}|${if (it.approved) 1 else 0}|${it.tokenHash}|${it.name}" }.toSet()).apply()
    }
}
