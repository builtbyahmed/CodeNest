package com.codenest.ide.phone

import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Receives the wireless-debugging pairing code typed into CodeNest's
 * notification (the Settings pairing window stays open behind it), or Cancel.
 */
class PairingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        Log.i("CodeNest/Phone", "👆 [PairingReceiver]: ${intent?.action}")
        when (intent?.action) {
            PhoneControl.ACTION_PAIR_CODE -> {
                val code = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(PhoneControl.KEY_CODE)?.toString()
                if (!code.isNullOrBlank()) PhoneControl.onPairingCode(context, code)
            }
            PhoneControl.ACTION_PAIR_CANCEL -> PhoneControl.cancelPairing(context)
        }
    }
}
