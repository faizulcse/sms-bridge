package io.github.faizulcse.smsbridge

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * The Wi-Fi side of the bridge (PROTOCOL.md, Wi-Fi): a TLS server on any free port, announced over mDNS as
 * _smsbridge._tcp. Computers pair once with the code the screen shows, then say hello with their token on every
 * connection; approved ones get every SMS as a JSON line. One thread per computer (there are few); the listener hears
 * everything on the main thread.
 */
class WifiServer(
    private val context: Context,
    private val prefs: Prefs,
    private val device: () -> String,
    private val listener: Listener,
) {
    interface Listener {
        /** Listening on [port] (or failed: [problem]). */
        fun onWifiListening(port: Int?, problem: String?)
        fun onWifiClientsChanged(clients: List<Client>)
        /** A computer paired just now, or said hello but is not approved yet: ask the user. */
        fun onWifiAsk(client: Client)
        /** An approved computer is connected: send it what waited. */
        fun onWifiReady(client: Client)
        fun onPairingDone()
    }

    private val main = Handler(Looper.getMainLooper())
    private val random = SecureRandom()
    private val conns = ConcurrentHashMap<SSLSocket, Conn>()
    private var server: SSLServerSocket? = null
    private var pinger: ScheduledExecutorService? = null
    @Volatile private var running = false
    private val nsd = context.getSystemService(NsdManager::class.java)
    private var announced: NsdManager.RegistrationListener? = null
    private var port = 0
    private val fingerprint by lazy { WifiKey.fingerprint() }

    // --- Pairing window --------------------------------------------------------------------------------------------

    private class Window(val code: String, val until: Long, var tries: Int = 0)

    @Volatile private var window: Window? = null

    /** Opens pairing for 2 minutes: returns the 6-digit code to show. */
    fun openPairing(): Pairing {
        val code = "%06d".format(random.nextInt(1_000_000))
        val w = Window(code, System.currentTimeMillis() + PAIRING_MS)
        window = w
        return Pairing(code, w.until)
    }

    fun closePairing() {
        window = null
    }

    // --- Lifecycle -------------------------------------------------------------------------------------------------

    fun start() {
        running = true
        Thread({ listen() }, "wifi-accept").start()
        pinger = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay({ pingAll() }, PING_S, PING_S, TimeUnit.SECONDS)
        }
    }

    fun stop() {
        running = false
        window = null
        unannounce()
        runCatching { server?.close() }
        server = null
        pinger?.shutdownNow()
        pinger = null
        conns.values.toList().forEach { it.close("the bridge stopped") }
        conns.clear()
        main.post { listener.onWifiClientsChanged(emptyList()) }
    }

    private fun listen() {
        val s = try {
            (WifiKey.sslContext().serverSocketFactory.createServerSocket(0) as SSLServerSocket).also { ss ->
                ss.enabledProtocols = ss.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
            }
        } catch (e: Exception) {
            Log.w(TAG, "wifi server: $e")
            main.post { listener.onWifiListening(null, "Could not start the Wi-Fi server: ${e.message}") }
            return
        }
        server = s
        port = s.localPort
        Log.i(TAG, "wifi: listening on $port")
        main.post {
            listener.onWifiListening(port, null)
            announce()
        }
        while (running) {
            val socket = try {
                s.accept() as SSLSocket
            } catch (e: Exception) {
                if (running) Log.w(TAG, "wifi accept: $e")
                break
            }
            val c = Conn(socket)
            conns[socket] = c
            Thread({ c.run() }, "wifi-client").start()
        }
    }

    // --- mDNS ------------------------------------------------------------------------------------------------------

    /** Announces the service (again: after a network change, the old announcement may be gone). */
    fun announce() {
        if (!running || port == 0) return
        unannounce()
        val info = NsdServiceInfo().apply {
            serviceName = "SMS Bridge on ${device()}".take(60)
            serviceType = Protocol.WIFI_SERVICE_TYPE
            setPort(this@WifiServer.port)  // not NsdServiceInfo.port, which is still 0
            setAttribute("v", Protocol.VERSION.toString())
            setAttribute("id", fingerprint.take(16))
            setAttribute("name", device().take(60))
        }
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "mdns: announced as ${info.serviceName}")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, error: Int) {
                Log.w(TAG, "mdns: registration failed $error")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, error: Int) = Unit
        }
        announced = l
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l) }.onFailure { Log.w(TAG, "mdns: $it") }
    }

    private fun unannounce() {
        announced?.let { runCatching { nsd.unregisterService(it) } }
        announced = null
    }

    // --- Sending ---------------------------------------------------------------------------------------------------

    private fun listening() = conns.values.filter { it.id != null && it.approved }

    /** How many approved computers are connected now. */
    fun listeningCount(): Int = listening().size

    /** Sends one SMS line to every approved computer; [onDone] (main thread) hears who got it. Returns how many. */
    fun send(sms: Sms, onDone: ((Delivery) -> Unit)? = null): Int {
        val targets = listening()
        if (targets.isEmpty()) return 0
        val line = Protocol.wifiSms(sms.from, sms.body, sms.at)
        val delivered = mutableListOf<String>()
        val failed = mutableListOf<Pair<String, String>>()
        var left = targets.size
        for (t in targets) {
            t.write(line) { error ->
                synchronized(this) {
                    if (error == null) delivered += t.name else failed += t.name to error
                    if (--left == 0 && onDone != null) {
                        val d = Delivery(delivered.toList(), failed.toList())
                        main.post { onDone(d) }
                    }
                }
            }
        }
        return targets.size
    }

    fun sendTo(id: String, sms: Sms) {
        conns.values.find { it.id == id }?.write(Protocol.wifiSms(sms.from, sms.body, sms.at))
    }

    /** The user allowed (or renamed) a computer: it starts getting SMS, and hears so in an info line. */
    fun setApproved(id: String, name: String) {
        conns.values.filter { it.id == id }.forEach {
            it.approved = true
            it.name = name
            it.write(Protocol.wifiInfo(BuildConfig.VERSION_NAME, device(), true))
        }
        publish()
    }

    /** Closes the computer's link (denied, removed). */
    fun disconnect(id: String, why: String = "unauthorized") {
        conns.values.filter { it.id == id }.forEach {
            it.write(Protocol.wifiError(why))
            it.close(why)
        }
    }

    private fun publish() {
        val list = conns.values.filter { it.id != null }.map { it.client() }
        main.post { listener.onWifiClientsChanged(list) }
    }

    private fun pingAll() {
        val now = System.currentTimeMillis()
        for (c in conns.values) {
            if (now - c.lastSeen > DEAD_MS) c.close("no answer for ${DEAD_MS / 1000} s") else if (c.id != null) c.write(Protocol.WIFI_PING)
        }
    }

    // --- One computer ----------------------------------------------------------------------------------------------

    private inner class Conn(val socket: SSLSocket) {
        @Volatile var id: String? = null
        @Volatile var name = ""
        @Volatile var approved = false
        @Volatile var lastSeen = System.currentTimeMillis()
        @Volatile private var closed = false
        private val writer: ExecutorService = Executors.newSingleThreadExecutor()
        private val remote = socket.inetAddress?.hostAddress ?: "?"
        private lateinit var out: OutputStreamWriter

        fun client() = Client("wifi:$id", name, subscribed = true, approved = approved, wifi = true, where = remote)

        fun write(line: String, done: ((String?) -> Unit)? = null) {
            if (closed) {
                done?.invoke("it disconnected")
                return
            }
            runCatching {
                writer.execute {
                    try {
                        out.write(line)
                        out.flush()
                        done?.invoke(null)
                    } catch (e: Exception) {
                        done?.invoke("it disconnected")
                        close("write failed")
                    }
                }
            }.onFailure { done?.invoke("it disconnected") }
        }

        fun close(why: String) {
            if (closed) return
            closed = true
            Log.i(TAG, "wifi: closed $remote ($why)")
            // Lets queued lines (an error) go out first.
            runCatching { writer.execute { runCatching { socket.close() } } }
            writer.shutdown()
            main.postDelayed({ runCatching { socket.close() } }, 1000)
            conns.remove(socket)
            if (id != null) publish()
        }

        fun run() {
            try {
                socket.soTimeout = READ_TIMEOUT_MS
                socket.startHandshake()
                out = OutputStreamWriter(socket.outputStream, Charsets.UTF_8)
                val input = InputStreamReader(socket.inputStream, Charsets.UTF_8)
                val line = StringBuilder()
                val buf = CharArray(1024)
                while (!closed) {
                    val n = try {
                        input.read(buf)
                    } catch (_: SocketTimeoutException) {
                        // A computer that never says hello is not kept; an authed one is judged by the pinger.
                        if (id == null) return close("no hello") else continue
                    }
                    if (n < 0) return close("it disconnected")
                    lastSeen = System.currentTimeMillis()
                    for (i in 0 until n) {
                        val ch = buf[i]
                        if (ch == '\n') {
                            handle(line.toString())
                            line.setLength(0)
                        } else if (line.length < Protocol.WIFI_MAX_LINE) {
                            line.append(ch)
                        } else {
                            write(Protocol.wifiError("protocol"))
                            return close("line too long")
                        }
                    }
                }
            } catch (e: Exception) {
                close("${e.javaClass.simpleName}: ${e.message}")
            }
        }

        private fun handle(text: String) {
            if (text.isBlank()) return
            val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
            when (msg.optString("type")) {
                "ping" -> write(Protocol.WIFI_PONG)
                "pong" -> Unit
                "hello" -> hello(msg)
                "pair" -> pair(msg)
            }
        }

        private fun hello(msg: JSONObject) {
            val hash = sha256(msg.optString("token"))
            val known = prefs.wifiComputers.find { MessageDigest.isEqual(it.tokenHash.toByteArray(), hash.toByteArray()) }
            if (known == null) {
                write(Protocol.wifiError("unauthorized"))
                return close("unknown token")
            }
            // The same computer again (it reconnected before the old link timed out): keep the new link only.
            conns.values.filter { it !== this && it.id == known.id }.forEach { it.close("replaced by a new connection") }
            id = known.id
            name = known.name
            approved = known.approved
            write(Protocol.wifiInfo(BuildConfig.VERSION_NAME, device(), approved))
            publish()
            val c = client()
            main.post { if (c.approved) listener.onWifiReady(c) else listener.onWifiAsk(c) }
        }

        private fun pair(msg: JSONObject) {
            val w = window
            val code = msg.optString("code")
            val ok = synchronized(this@WifiServer) {
                when {
                    w == null || System.currentTimeMillis() > w.until -> "pairing_closed"
                    w.tries >= MAX_TRIES -> "too_many_tries"
                    !MessageDigest.isEqual(code.toByteArray(), w.code.toByteArray()) -> {
                        w.tries++
                        if (w.tries >= MAX_TRIES) window = null
                        "unauthorized"
                    }
                    else -> {
                        window = null
                        null
                    }
                }
            }
            if (ok != null) {
                write(Protocol.wifiError(ok))
                return close("pairing refused: $ok")
            }
            val newId = hex(ByteArray(8).also { random.nextBytes(it) })
            val token = Base64.encodeToString(ByteArray(32).also { random.nextBytes(it) }, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            val given = msg.optString("name").trim().take(60).ifEmpty { "Computer $remote" }
            prefs.saveWifi(WifiComputer(newId, given, sha256(token), approved = false))
            id = newId
            name = given
            approved = false
            write(Protocol.wifiPaired(newId, token))
            write(Protocol.wifiInfo(BuildConfig.VERSION_NAME, device(), false))
            publish()
            val c = client()
            main.post {
                listener.onPairingDone()
                listener.onWifiAsk(c)
            }
        }
    }

    companion object {
        private const val TAG = "SmsBridge"
        private const val PAIRING_MS = 2 * 60_000L
        private const val MAX_TRIES = 5
        private const val PING_S = 15L
        /** No line (not even a pong) for this long: the link is dead. */
        private const val DEAD_MS = 35_000L
        private const val READ_TIMEOUT_MS = 20_000

        fun sha256(s: String): String = hex(MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8)))

        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    }
}
