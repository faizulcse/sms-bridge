package io.github.faizulcse.smsbridge

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import java.net.Inet4Address

/**
 * Runs the bridge while it is on: a foreground service (type connectedDevice) that owns the transports Connect over
 * names (Bluetooth: advertiser + GATT server; Wi-Fi: TLS server + mDNS) and the backlog they share. SMS reach it
 * through [submit] and go to every approved computer on either; when it is not running they are counted as missed.
 */
class BridgeService : Service(), GattServer.Listener, WifiServer.Listener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var manager: BluetoothManager
    private var gatt: GattServer? = null
    private var advertiser: BleAdvertiser? = null
    private var wifi: WifiServer? = null
    private val backlog = Backlog()
    private var transport = Transport.WIFI
    private var btReceiver = false
    private var btClients = emptyList<Client>()
    private var wifiClients = emptyList<Client>()
    private var wifiLock: WifiManager.WifiLock? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private val btState = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                BluetoothAdapter.STATE_ON -> startBle()
                BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                    stopBle()
                    Bridge.update { it.copy(bluetoothOn = false, advertising = false, problem = null) }
                    refreshNotification()
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        manager = getSystemService(BluetoothManager::class.java)
        createChannels()
        transport = prefs.connectOver
        if (transport.bluetooth && missingBluetoothPermissions(this).isNotEmpty()) {
            // Starting a connectedDevice service without them throws on Android 14+.
            Bridge.update { it.copy(running = false, problem = "Grant the Bluetooth permissions first, or choose Wi-Fi.") }
            runCatching { startForegroundCompat(buildNotification("Missing Bluetooth permissions")) }
            stopSelf()
            return
        }
        startForegroundCompat(buildNotification("Starting…"))
        instance = this
        Bridge.update { it.copy(running = true, problem = null, transport = transport) }
        startTransports()
        main.postDelayed(pruner, 15_000)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val address = intent?.getStringExtra(EXTRA_ADDRESS)
        when (intent?.action) {
            ACTION_ALLOW -> address?.let { approve(it, true) }
            ACTION_DENY -> address?.let { approve(it, false) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            main.removeCallbacksAndMessages(null)
            stopTransports()
            backlog.clear()
        }
        Bridge.update {
            it.copy(running = false, advertising = false, clients = emptyList(), asking = emptyList(), queued = 0, wifiListening = false, pairing = null)
        }
        getSystemService(NotificationManager::class.java).cancel(ASK_ID)
        super.onDestroy()
    }

    // --- Transports ------------------------------------------------------------------------------------------------

    private fun startTransports() {
        if (transport.bluetooth) {
            if (missingBluetoothPermissions(this).isEmpty()) {
                ContextCompat.registerReceiver(this, btState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
                btReceiver = true
                startBle()
            } else {
                Bridge.update { it.copy(problem = "Grant the Bluetooth permissions for Bluetooth, or choose Wi-Fi.") }
            }
        }
        if (transport.wifi) startWifi()
    }

    private fun stopTransports() {
        if (btReceiver) runCatching { unregisterReceiver(btState) }
        btReceiver = false
        stopBle()
        stopWifi()
        btClients = emptyList()
        wifiClients = emptyList()
    }

    /** Connect over changed: restarts the bridge on the new transports. Paired and approved computers stay. */
    fun applyTransport(t: Transport) {
        prefs.connectOver = t
        if (t == transport) return
        stopTransports()
        transport = t
        Bridge.update {
            it.copy(transport = t, problem = null, clients = emptyList(), asking = emptyList(), advertising = false, wifiListening = false, pairing = null)
        }
        getSystemService(NotificationManager::class.java).cancel(ASK_ID)
        startTransports()
        refreshNotification()
    }

    /** The computers of the transport in use, as the screen and the notification show them. */
    private fun publishClients() {
        val all = btClients + wifiClients
        Bridge.update { s -> s.copy(clients = all, asking = s.asking.mapNotNull { a -> all.find { it.address == a.address && it.subscribed && !it.approved } }) }
        holdWifi(wifiClients.isNotEmpty())
        refreshNotification()
    }

    // --- Wi-Fi -----------------------------------------------------------------------------------------------------

    private fun startWifi() {
        val check = runCatching { WifiKey.checkCode() }.getOrElse {
            Bridge.update { s -> s.copy(problem = "Could not make the Wi-Fi key: ${it.message}") }
            return
        }
        Bridge.update { it.copy(checkCode = check) }
        wifi = WifiServer(this, prefs, ::deviceName, this).also { it.start() }
        watchNetwork()
    }

    private fun stopWifi() {
        netCallback?.let { runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }
        netCallback = null
        wifi?.stop()
        wifi = null
        wifiPort = null
        wifiIp = null
        holdWifi(false)
        Bridge.update { it.copy(wifiListening = false, wifiAddress = null, pairing = null) }
    }

    /** Follows the Wi-Fi network: the address to show, and a new mDNS announcement after a change. */
    private fun watchNetwork() {
        val cm = getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                val ip = lp.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address }?.hostAddress
                main.post {
                    wifiIp = ip
                    Bridge.update { it.copy(onWifi = true, wifiAddress = addressShown()) }
                    wifi?.announce()
                }
            }

            override fun onLost(network: Network) {
                main.post {
                    wifiIp = null
                    Bridge.update { it.copy(onWifi = false, wifiAddress = null) }
                }
            }
        }
        netCallback = cb
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build()
        runCatching { cm.registerNetworkCallback(request, cb) }.onFailure { Log.w(TAG, "network callback: $it") }
    }

    private var wifiPort: Int? = null
    private var wifiIp: String? = null

    /** "192.168.1.2:41234", for typing on a computer where mDNS does not work. */
    private fun addressShown(): String? = wifiIp?.let { ip -> wifiPort?.let { "$ip:$it" } ?: ip }

    /** Keeps Wi-Fi awake with the screen off while a computer is connected over it. */
    @Suppress("DEPRECATION")
    private fun holdWifi(on: Boolean) {
        if (on && wifiLock == null) {
            wifiLock = getSystemService(WifiManager::class.java).createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "sms-bridge").also {
                it.setReferenceCounted(false)
                it.acquire()
            }
        } else if (!on) {
            wifiLock?.let { runCatching { it.release() } }
            wifiLock = null
        }
    }

    override fun onWifiListening(port: Int?, problem: String?) {
        wifiPort = port
        Bridge.update { s -> s.copy(wifiListening = port != null, problem = problem ?: s.problem, wifiAddress = addressShown()) }
        refreshNotification()
    }

    override fun onWifiClientsChanged(clients: List<Client>) {
        wifiClients = clients
        publishClients()
    }

    override fun onWifiAsk(client: Client) {
        Bridge.update { s -> s.copy(asking = s.asking.filter { it.address != client.address } + client) }
        askNotification(client)
    }

    override fun onWifiReady(client: Client) = flushBacklog(client.address)

    override fun onPairingDone() {
        Bridge.update { it.copy(pairing = null) }
    }

    /** Opens pairing over Wi-Fi for 2 minutes; the screen shows the code. */
    fun openPairing() {
        val w = wifi ?: return
        val p = w.openPairing()
        Bridge.update { it.copy(pairing = p) }
        main.postDelayed({ if (Bridge.state.value.pairing == p) closePairing() }, p.until - System.currentTimeMillis())
    }

    fun closePairing() {
        wifi?.closePairing()
        Bridge.update { it.copy(pairing = null) }
    }

    // --- Bluetooth -------------------------------------------------------------------------------------------------

    private fun startBle() {
        val adapter = manager.adapter
        if (adapter == null) {
            Bridge.update { it.copy(problem = "This phone has no Bluetooth.") }
            return
        }
        if (!adapter.isEnabled) {
            Bridge.update { it.copy(bluetoothOn = false, advertising = false) }
            refreshNotification()
            return
        }
        stopBle()
        Bridge.update { it.copy(bluetoothOn = true, problem = null) }
        val info = { Protocol.info(BuildConfig.VERSION_NAME, deviceName()).toByteArray(Charsets.UTF_8) }
        gatt = GattServer(this, manager, prefs.requirePairing, info, { prefs.approved[it] }, this).also { it.open() }
        advertiser = BleAdvertiser(adapter) { ok, problem ->
            main.post {
                Bridge.update { it.copy(advertising = ok, problem = problem) }
                refreshNotification()
            }
        }
    }

    private fun stopBle() {
        advertiser?.stop()
        advertiser = null
        gatt?.close()
        gatt = null
    }

    override fun onReady(ok: Boolean) {
        if (ok) {
            advertiser?.start()
        } else {
            Bridge.update { it.copy(problem = "Could not start the Bluetooth GATT server. Turn Bluetooth off and on.") }
        }
    }

    override fun onClientsChanged(clients: List<Client>) {
        // A busy radio misses the computer's packets and macOS drops the link after 0.72 s: advertise slowly while
        // a computer is connected (it still advertises, so the computer can reconnect).
        advertiser?.setFast(clients.isEmpty())
        btClients = clients
        publishClients()
    }

    override fun onSubscribed(client: Client) {
        if (!client.subscribed) return
        val known = prefs.approved
        if (client.address in known) {
            gatt?.setApproved(client.address, true)?.let { flushBacklog(it.address) }
        } else {
            Bridge.update { s -> s.copy(asking = s.asking.filter { it.address != client.address } + client) }
            askNotification(client)
        }
    }

    /** The user's answer to "Send SMS to …?", with the name they gave the computer. */
    fun approve(address: String, allow: Boolean, name: String? = null) {
        val client = Bridge.state.value.asking.find { it.address == address } ?: Bridge.state.value.clients.find { it.address == address }
        Bridge.update { s -> s.copy(asking = s.asking.filter { it.address != address }) }
        getSystemService(NotificationManager::class.java).cancel(ASK_ID)
        val wifiId = address.removePrefix("wifi:").takeIf { address.startsWith("wifi:") }
        if (wifiId != null) {
            if (allow) {
                val n = name?.trim()?.takeIf { it.isNotEmpty() }?.take(60) ?: client?.name ?: "Computer"
                prefs.wifiComputers.find { it.id == wifiId }?.let { prefs.saveWifi(it.copy(name = n, approved = true)) }
                wifi?.setApproved(wifiId, n)
                flushBacklog(address)
            } else {
                // Deny also ends the pairing: the computer must pair again with a new code.
                prefs.forgetWifi(wifiId)
                wifi?.disconnect(wifiId)
            }
        } else if (allow) {
            val n = name?.trim()?.takeIf { it.isNotEmpty() }?.take(60) ?: client?.name ?: GattServer.fallbackName(address)
            prefs.approve(address, n)
            gatt?.rename(address, n)
            gatt?.setApproved(address, true)
            flushBacklog(address)
        } else {
            gatt?.disconnect(address)
        }
        Bridge.state.value.asking.firstOrNull()?.let { askNotification(it) }
    }

    /** Remove: a Bluetooth computer must be approved again; a Wi-Fi one loses its token and must pair again. */
    fun forget(address: String) {
        if (address.startsWith("wifi:")) {
            val id = address.removePrefix("wifi:")
            prefs.forgetWifi(id)
            wifi?.disconnect(id)
            return
        }
        prefs.forget(address)
        gatt?.setApproved(address, false)
        gatt?.disconnect(address)
    }

    /** Applies a changed "require pairing" by rebuilding the GATT server. */
    fun restartBle() = startBle()

    private fun flushBacklog(address: String) {
        val items = backlog.drain(System.currentTimeMillis())
        for (sms in items) {
            if (address.startsWith("wifi:")) wifi?.sendTo(address.removePrefix("wifi:"), sms) else gatt?.sendTo(address, Protocol.smsLine(sms.from, sms.body, sms.at))
        }
        if (items.isNotEmpty()) {
            Bridge.update { s -> s.copy(sent = s.sent + items.size) }
            items.forEach { Bridge.addRecent(Recent(it.from, it.at, "sent after waiting")) }
        }
        Bridge.update { it.copy(queued = backlog.size) }
    }

    private val pruner = object : Runnable {
        override fun run() {
            val dropped = backlog.prune(System.currentTimeMillis())
            if (dropped > 0) Log.i(TAG, "dropped $dropped queued SMS after 2 minutes")
            Bridge.update { it.copy(queued = backlog.size) }
            main.postDelayed(this, 15_000)
        }
    }

    // --- SMS -------------------------------------------------------------------------------------------------------

    /**
     * Passes an SMS on to the computers (a test one skips the filter). [onTest], for the test dialog, hears what became
     * of it once every computer got it or failed: Recent then shows the outcome too.
     */
    fun submit(sms: Sms, test: Boolean = false, onTest: ((TestOutcome) -> Unit)? = null) {
        // Never the text: sender and length only.
        Log.i(TAG, "SMS from ${sms.from}, ${sms.body.length} chars")
        if (!test && !prefs.filter.accepts(sms.from, sms.body)) {
            Bridge.addRecent(Recent(sms.from, sms.at, "skipped by the filter"))
            return
        }
        val g = gatt
        val w = wifi
        if (g == null && w == null) {
            onTest?.invoke(TestOutcome.Failed("Neither Wi-Fi nor Bluetooth is ready. Stop and Start the bridge."))
            return
        }
        // Each transport reports once; the test dialog hears the two put together.
        val parts = listOfNotNull(g?.listeningCount()?.takeIf { it > 0 }, w?.listeningCount()?.takeIf { it > 0 }).size
        val got = mutableListOf<Delivery>()
        val collect: ((Delivery) -> Unit)? = onTest?.let {
            { d: Delivery ->
                got += d
                if (got.size == parts) report(sms, Delivery(got.flatMap { it.delivered }, got.flatMap { it.failed }), it)
            }
        }
        val nBt = if (g != null && g.listeningCount() > 0) g.send(Protocol.smsLine(sms.from, sms.body, sms.at), collect) else 0
        val nWifi = if (w != null && w.listeningCount() > 0) w.send(sms, collect) else 0
        val n = nBt + nWifi
        if (n > 0) {
            Bridge.update { it.copy(sent = it.sent + 1) }
            Bridge.addRecent(Recent(sms.from, sms.at, if (n == 1) "sent" else "sent to $n computers"))
        } else {
            backlog.add(sms, System.currentTimeMillis())
            Bridge.update { it.copy(queued = backlog.size) }
            Bridge.addRecent(Recent(sms.from, sms.at, "queued: no computer listening"))
            onTest?.invoke(TestOutcome.Queued)
        }
    }

    private fun report(sms: Sms, d: Delivery, onTest: (TestOutcome) -> Unit) {
            when {
                d.failed.isEmpty() -> onTest(TestOutcome.Sent(d.delivered))
                d.delivered.isEmpty() -> {
                    Bridge.addRecent(Recent(sms.from, sms.at, "not delivered: " + d.failed.joinToString { "${it.first}: ${it.second}" }))
                    onTest(TestOutcome.Failed(d.failed.joinToString("\n") { "${it.first}: ${it.second}" }))
                }
                else -> {
                    Bridge.addRecent(Recent(sms.from, sms.at, "not delivered to " + d.failed.joinToString { it.first }))
                    onTest(TestOutcome.Partly(d.delivered, d.failed))
                }
            }
    }

    // --- Notifications ---------------------------------------------------------------------------------------------

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_RUN, "Bridge running", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ASK, "Computer approval", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun buildNotification(text: String): Notification = NotificationCompat.Builder(this, CH_RUN)
        .setSmallIcon(R.drawable.ic_notify)
        .setContentTitle("SMS Bridge")
        .setContentText(text)
        .setOngoing(true)
        .setOnlyAlertOnce(true)
        .setContentIntent(openApp())
        .build()

    private fun statusText(): String {
        val s = Bridge.state.value
        val listening = s.clients.filter { it.subscribed && it.approved }
        return when {
            s.problem != null -> s.problem
            listening.isNotEmpty() -> "Connected to " + listening.joinToString { it.name }
            transport.wifi && !s.onWifi && !(transport.bluetooth && s.bluetoothOn) -> "Not on Wi-Fi"
            transport == Transport.BLUETOOTH && !s.bluetoothOn -> "Bluetooth is off"
            s.asking.isNotEmpty() -> "Waiting for your approval"
            else -> "Waiting for a connection"
        }
    }

    private fun refreshNotification() {
        if (instance !== this) return
        getSystemService(NotificationManager::class.java).notify(RUN_ID, buildNotification(statusText()))
    }

    private fun askNotification(c: Client) {
        fun action(act: String, code: Int) = PendingIntent.getService(
            this, code, Intent(this, BridgeService::class.java).setAction(act).putExtra(EXTRA_ADDRESS, c.address),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n = NotificationCompat.Builder(this, CH_ASK)
            .setSmallIcon(R.drawable.ic_notify)
            .setContentTitle("Send SMS to ${c.name}?")
            .setContentText("${c.where}${if (c.wifi) " (Wi-Fi)" else ""} wants to receive this phone's SMS.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openApp())
            .addAction(0, "Allow", action(ACTION_ALLOW, 1))
            .addAction(0, "Deny", action(ACTION_DENY, 2))
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(ASK_ID, n)
    }

    private fun startForegroundCompat(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        ServiceCompat.startForeground(this, RUN_ID, n, type)
    }

    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() }
            ?: "${Build.MANUFACTURER} ${Build.MODEL}"

    companion object {
        private const val TAG = "SmsBridge"
        private const val CH_RUN = "run"
        private const val CH_ASK = "ask"
        private const val RUN_ID = 1
        private const val ASK_ID = 2
        const val ACTION_ALLOW = "io.github.faizulcse.smsbridge.ALLOW"
        const val ACTION_DENY = "io.github.faizulcse.smsbridge.DENY"
        const val EXTRA_ADDRESS = "address"

        /** The running service, if any (same process as the receiver and the screen). */
        @Volatile
        var instance: BridgeService? = null
            private set

        fun start(context: Context) {
            Prefs(context).wanted = true
            ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
        }

        fun stop(context: Context) {
            Prefs(context).wanted = false
            context.stopService(Intent(context, BridgeService::class.java))
        }

        fun missingBluetoothPermissions(context: Context): List<String> =
            if (Build.VERSION.SDK_INT >= 31) {
                listOf(Manifest.permission.BLUETOOTH_ADVERTISE, Manifest.permission.BLUETOOTH_CONNECT)
                    .filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
            } else {
                emptyList()
            }
    }
}
