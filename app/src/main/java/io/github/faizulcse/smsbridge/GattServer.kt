package io.github.faizulcse.smsbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * The GATT server: the SMS service with its Notify and Info characteristics, the connected computers, and the
 * outgoing notifications, sent one at a time (the next after onNotificationSent). Everything runs on the main thread.
 */
@SuppressLint("MissingPermission") // The service checks the Bluetooth permissions before creating this.
class GattServer(
    private val context: Context,
    private val manager: BluetoothManager,
    private val requirePairing: Boolean,
    private val info: () -> ByteArray,
    /** The name the user gave a computer, if any. */
    private val savedName: (address: String) -> String?,
    private val listener: Listener,
) {
    interface Listener {
        fun onReady(ok: Boolean)
        fun onClientsChanged(clients: List<Client>)
        /** A computer turned notifications on (or off). */
        fun onSubscribed(client: Client)
    }

    private class Conn(val device: BluetoothDevice, var client: Client)


    @android.annotation.SuppressLint("MissingPermission")
    private fun paired(device: BluetoothDevice) = runCatching { device.bondState == BluetoothDevice.BOND_BONDED }.getOrDefault(false)

    /**
     * One line on its way to some computers: how many chunks each still needs, and the first reason one failed.
     * Reports once, when every computer is done.
     */
    private class Job(left: Map<String, Int>, private val names: Map<String, String>, private val onDone: (Delivery) -> Unit) {
        private val left = left.toMutableMap()
        private val failed = LinkedHashMap<String, String>()
        private var reported = false

        fun chunkDone(address: String, error: String?) {
            if (error != null) failed.putIfAbsent(address, error)
            val n = (left[address] ?: return) - 1
            if (n <= 0) left.remove(address) else left[address] = n
            report()
        }

        /** Every chunk still due for [address] is lost (it disconnected, or the server closed). */
        fun lost(address: String, error: String) {
            if (left.remove(address) != null) failed.putIfAbsent(address, error)
            report()
        }

        private fun report() {
            if (reported || left.isNotEmpty()) return
            reported = true
            onDone(
                Delivery(
                    delivered = names.filterKeys { it !in failed }.values.toList(),
                    failed = failed.map { (a, why) -> (names[a] ?: a) to why },
                ),
            )
        }
    }

    private class Out(val address: String, val chunk: ByteArray, val job: Job?, var tries: Int = 0)

    private val main = Handler(Looper.getMainLooper())
    private var server: BluetoothGattServer? = null
    private lateinit var sms: BluetoothGattCharacteristic
    private val conns = LinkedHashMap<String, Conn>()
    private val outbox = ArrayDeque<Out>()
    private var inFlight: Out? = null
    private var sendSeq = 0

    val clients: List<Client> get() = conns.values.map { it.client }

    fun open() {
        val service = BluetoothGattService(Protocol.SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY)
        sms = BluetoothGattCharacteristic(Protocol.SMS_CHARACTERISTIC, BluetoothGattCharacteristic.PROPERTY_NOTIFY, 0)
        val cccdPermissions = if (requirePairing) {
            BluetoothGattDescriptor.PERMISSION_READ_ENCRYPTED or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED
        } else {
            BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE
        }
        sms.addDescriptor(BluetoothGattDescriptor(Protocol.CCCD, cccdPermissions))
        service.addCharacteristic(sms)
        service.addCharacteristic(
            BluetoothGattCharacteristic(
                Protocol.INFO_CHARACTERISTIC,
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ,
            ),
        )
        val s = manager.openGattServer(context, callback)
        if (s == null) {
            listener.onReady(false)
            return
        }
        server = s
        if (!s.addService(service)) listener.onReady(false)
    }

    fun close() {
        main.removeCallbacksAndMessages(null)
        (outbox + listOfNotNull(inFlight)).forEach { it.job?.lost(it.address, "the bridge stopped") }
        outbox.clear()
        inFlight = null
        server?.let { s ->
            conns.values.forEach { runCatching { s.cancelConnection(it.device) } }
            runCatching { s.close() }
        }
        server = null
        conns.clear()
        listener.onClientsChanged(emptyList())
    }

    /** Marks a computer approved (or not); returns it, if connected. */
    fun setApproved(address: String, approved: Boolean): Client? {
        val c = conns[address] ?: return null
        c.client = c.client.copy(approved = approved)
        listener.onClientsChanged(clients)
        return c.client
    }

    fun disconnect(address: String) {
        conns[address]?.let { server?.cancelConnection(it.device) }
    }

    /** How many approved computers have notifications on now. */
    fun listeningCount(): Int = conns.values.count { it.client.subscribed && it.client.approved }

    /**
     * Queues [line] for every approved, subscribed computer; returns how many. [onDone], if given, hears on the main
     * thread which computers got every chunk and why the others did not (only when there was at least one).
     */
    fun send(line: String, onDone: ((Delivery) -> Unit)? = null): Int {
        val bytes = line.toByteArray(Charsets.UTF_8)
        val targets = conns.values.filter { it.client.subscribed && it.client.approved }
        if (targets.isEmpty()) return 0
        val chunks = targets.associate { it.client.address to Chunker.split(bytes, Chunker.payloadSize(it.client.mtu)) }
        val job = onDone?.let { cb -> Job(chunks.mapValues { it.value.size }, targets.associate { it.client.address to it.client.name }, cb) }
        for (t in targets) chunks.getValue(t.client.address).forEach { outbox.addLast(Out(t.client.address, it, job)) }
        pump()
        return targets.size
    }

    fun sendTo(address: String, line: String) {
        conns[address]?.let { sendTo(it, line.toByteArray(Charsets.UTF_8)) }
        pump()
    }

    private fun sendTo(c: Conn, bytes: ByteArray) {
        for (chunk in Chunker.split(bytes, Chunker.payloadSize(c.client.mtu))) outbox.addLast(Out(c.client.address, chunk, null))
    }

    private fun pump() {
        if (inFlight != null) return
        val s = server ?: return
        while (true) {
            val next = outbox.removeFirstOrNull() ?: return
            val conn = conns[next.address]
            if (conn == null) {
                next.job?.chunkDone(next.address, "it disconnected")
                continue
            }
            if (!notify(s, conn.device, next.chunk)) {
                // The stack is busy: try the same chunk again shortly.
                if (++next.tries > 20) {
                    Log.w(TAG, "dropped a chunk for ${next.address} after 20 tries")
                    next.job?.chunkDone(next.address, "Bluetooth refused to send (busy)")
                    continue
                }
                outbox.addFirst(next)
                main.postDelayed({ pump() }, 50)
                return
            }
            inFlight = next
            val seq = ++sendSeq
            // If onNotificationSent never comes (the link dropped), go on anyway.
            main.postDelayed({
                val stuck = inFlight
                if (seq == sendSeq && stuck != null) {
                    inFlight = null
                    stuck.job?.chunkDone(stuck.address, "no answer from Bluetooth in 2 s")
                    pump()
                }
            }, 2000)
            return
        }
    }

    @Suppress("DEPRECATION")
    private fun notify(s: BluetoothGattServer, device: BluetoothDevice, chunk: ByteArray): Boolean = try {
        if (Build.VERSION.SDK_INT >= 33) {
            s.notifyCharacteristicChanged(device, sms, false, chunk) == BluetoothStatusCodes.SUCCESS
        } else {
            sms.value = chunk
            s.notifyCharacteristicChanged(device, sms, false)
        }
    } catch (e: Exception) {
        Log.w(TAG, "notify failed: $e")
        false
    }

    private fun update(address: String, f: (Client) -> Client) {
        val c = conns[address] ?: return
        c.client = f(c.client)
        listener.onClientsChanged(clients)
    }

    /**
     * The user's name for the computer, else the name Android knows (paired devices), else "Computer …F3:1F".
     * Never ask the computer itself: opening a client link to it makes Android tighten the connection timing and
     * the Mac's link then drops after a few seconds (supervision timeout).
     */
    private fun nameOf(d: BluetoothDevice): String =
        savedName(d.address) ?: runCatching { d.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackName(d.address)

    fun rename(address: String, name: String) = update(address) { it.copy(name = name) }

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            main.post { listener.onReady(status == BluetoothGatt.GATT_SUCCESS) }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            main.post {
                val a = device.address
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    if (a !in conns) conns[a] = Conn(device, Client(a, nameOf(device)))
                    Log.i(TAG, "connected: $a")
                    if (a in pairedSubscribed && paired(device)) {
                        update(a) { it.copy(subscribed = true) }
                        conns[a]?.let { listener.onSubscribed(it.client) }
                        Log.i(TAG, "subscribed again (paired): $a")
                    }
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    conns.remove(a)
                    (outbox.filter { it.address == a } + listOfNotNull(inFlight?.takeIf { it.address == a }))
                        .forEach { it.job?.lost(a, "it disconnected") }
                    outbox.removeAll { it.address == a }
                    if (inFlight?.address == a) inFlight = null
                    Log.i(TAG, "disconnected: $a")
                    pump()
                }
                listener.onClientsChanged(clients)
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            main.post { update(device.address) { it.copy(mtu = mtu) } }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            main.post {
                val done = inFlight
                if (done?.address == device.address) {
                    inFlight = null
                    done.job?.chunkDone(done.address, if (status == BluetoothGatt.GATT_SUCCESS) null else "Bluetooth error $status")
                    pump()
                }
            }
        }

        override fun onCharacteristicReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, characteristic: BluetoothGattCharacteristic) {
            val s = server ?: return
            if (characteristic.uuid != Protocol.INFO_CHARACTERISTIC) {
                s.sendResponse(device, requestId, BluetoothGatt.GATT_READ_NOT_PERMITTED, offset, null)
                return
            }
            val bytes = info()
            if (offset > bytes.size) {
                s.sendResponse(device, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null)
            } else {
                s.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, bytes.copyOfRange(offset, bytes.size))
            }
        }

        override fun onDescriptorReadRequest(device: BluetoothDevice, requestId: Int, offset: Int, descriptor: BluetoothGattDescriptor) {
            val on = conns[device.address]?.client?.subscribed == true
            val value = if (on) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
            server?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice, requestId: Int, descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean, responseNeeded: Boolean, offset: Int, value: ByteArray?,
        ) {
            val ok = descriptor.uuid == Protocol.CCCD && value != null && value.size == 2
            if (responseNeeded) {
                server?.sendResponse(device, requestId, if (ok) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, offset, value)
            }
            if (!ok) return
            val on = value!![0].toInt() and 0x03 != 0
            main.post {
                val a = device.address
                if (a !in conns) conns[a] = Conn(device, Client(a, nameOf(device)))
                update(a) { it.copy(subscribed = on) }
                if (on && paired(device)) pairedSubscribed += a else pairedSubscribed -= a
                conns[a]?.let { listener.onSubscribed(it.client) }
            }
        }
    }

    companion object {
        /**
         * Paired computers that turned SMS notifications on. Bluetooth keeps a paired client's subscription across
         * links, and the computer relies on it: after Stop and Start (Android keeps the computer's link up, so it
         * never subscribes again) or a reconnect, such a computer gets SMS again without writing the CCCD.
         */
        private val pairedSubscribed = mutableSetOf<String>()
        private const val TAG = "SmsBridge"

        /** "Computer …F3:1F" until the real name is known. */
        fun fallbackName(address: String) = "Computer …" + address.takeLast(5)
    }
}
