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
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Runs the bridge while it is on: a foreground service (type connectedDevice) that owns the advertiser, the GATT
 * server and the backlog. SMS reach it through [submit]; when it is not running they are counted as missed.
 */
class BridgeService : Service(), GattServer.Listener {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var manager: BluetoothManager
    private var gatt: GattServer? = null
    private var advertiser: BleAdvertiser? = null
    private val backlog = Backlog()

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
        val missing = missingBluetoothPermissions(this)
        if (missing.isNotEmpty()) {
            // Starting a connectedDevice service without them throws on Android 14+.
            Bridge.update { it.copy(running = false, problem = "Grant the Bluetooth permissions first.") }
            runCatching { startForegroundCompat(buildNotification("Missing Bluetooth permissions")) }
            stopSelf()
            return
        }
        startForegroundCompat(buildNotification("Starting…"))
        instance = this
        Bridge.update { it.copy(running = true, problem = null) }
        ContextCompat.registerReceiver(this, btState, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        startBle()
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
            runCatching { unregisterReceiver(btState) }
            stopBle()
            backlog.clear()
        }
        Bridge.update { it.copy(running = false, advertising = false, clients = emptyList(), asking = emptyList(), queued = 0) }
        getSystemService(NotificationManager::class.java).cancel(ASK_ID)
        super.onDestroy()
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
        Bridge.update { s -> s.copy(clients = clients, asking = s.asking.mapNotNull { a -> clients.find { it.address == a.address && it.subscribed } }) }
        refreshNotification()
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
        if (allow) {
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

    fun forget(address: String) {
        prefs.forget(address)
        gatt?.setApproved(address, false)
        gatt?.disconnect(address)
    }

    /** Applies a changed "require pairing" by rebuilding the GATT server. */
    fun restartBle() = startBle()

    private fun flushBacklog(address: String) {
        val items = backlog.drain(System.currentTimeMillis())
        for (sms in items) gatt?.sendTo(address, Protocol.smsLine(sms.from, sms.body, sms.at))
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

    /** Passes one SMS on, or keeps it for 2 minutes if no approved computer listens. [test]: skips the filter. */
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
        if (g == null) {
            onTest?.invoke(TestOutcome.Failed("Bluetooth is not ready: the bridge has no GATT server. Stop and Start it."))
            return
        }
        val n = g.send(Protocol.smsLine(sms.from, sms.body, sms.at)) { d ->
            if (onTest == null) return@send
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
            !s.bluetoothOn -> "Bluetooth is off"
            s.problem != null -> s.problem
            listening.isNotEmpty() -> "Connected to " + listening.joinToString { it.name }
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
            .setContentText("${c.address} wants to receive this phone's SMS.")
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
