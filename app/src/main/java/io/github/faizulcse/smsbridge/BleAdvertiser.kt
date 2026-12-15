package io.github.faizulcse.smsbridge

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.os.ParcelUuid
import android.util.Log

/** Advertises the SMS Bridge service: the UUID in the advertisement (browsers filter on it), the name in the scan response. */
@SuppressLint("MissingPermission")
class BleAdvertiser(private val adapter: BluetoothAdapter, private val onResult: (ok: Boolean, problem: String?) -> Unit) {
    private var active = false
    private var withName = true

    private val callback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            active = true
            onResult(true, null)
        }

        override fun onStartFailure(errorCode: Int) {
            active = false
            if (errorCode == ADVERTISE_FAILED_ALREADY_STARTED) {
                active = true
                onResult(true, null)
                return
            }
            if (errorCode == ADVERTISE_FAILED_DATA_TOO_LARGE && withName) {
                // A long Bluetooth name does not fit in 31 bytes: advertise without it.
                withName = false
                start()
                return
            }
            Log.w("SmsBridge", "advertising failed: $errorCode")
            onResult(false, describe(errorCode))
        }
    }

    fun start() {
        val advertiser = adapter.bluetoothLeAdvertiser
        if (advertiser == null || !adapter.isMultipleAdvertisementSupported) {
            onResult(false, "This phone cannot act as a Bluetooth LE peripheral, so computers cannot connect to it.")
            return
        }
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .addServiceUuid(ParcelUuid(Protocol.SERVICE))
            .build()
        val scanResponse = AdvertiseData.Builder().setIncludeDeviceName(withName).build()
        advertiser.startAdvertising(settings, data, scanResponse, callback)
    }

    fun stop() {
        if (!active) return
        active = false
        runCatching { adapter.bluetoothLeAdvertiser?.stopAdvertising(callback) }
    }

    private fun describe(code: Int) = when (code) {
        AdvertiseCallback.ADVERTISE_FAILED_TOO_MANY_ADVERTISERS -> "Too many apps are advertising over Bluetooth. Close some, then Stop and Start."
        AdvertiseCallback.ADVERTISE_FAILED_FEATURE_UNSUPPORTED -> "This phone cannot act as a Bluetooth LE peripheral."
        AdvertiseCallback.ADVERTISE_FAILED_INTERNAL_ERROR -> "Bluetooth refused to advertise (internal error). Turn Bluetooth off and on."
        else -> "Bluetooth refused to advertise (error $code)."
    }
}
