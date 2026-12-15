package io.github.faizulcse.smsbridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/** Every incoming SMS: joined across its parts, then handed to the running bridge (or counted as missed). */
class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }.getOrNull().orEmpty()
            .filterNotNull()
            .map { SmsPart(it.displayOriginatingAddress ?: it.originatingAddress, it.displayMessageBody ?: it.messageBody, it.timestampMillis) }
        val now = System.currentTimeMillis()
        val service = BridgeService.instance
        for (sms in SmsJoiner.join(parts, now)) {
            if (service != null) {
                service.submit(sms)
            } else {
                Log.i("SmsBridge", "SMS from ${sms.from} missed: the bridge is stopped")
                Bridge.missed(sms.from, sms.at)
            }
        }
    }
}
