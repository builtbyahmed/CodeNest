package com.codenest.ide

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Brings the backend up again after a reboot (or an app update), so opening the
 * app always lands on a live editor with no manual reconnect.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        Log.i("CodeNest/Boot", "👆 [onReceive]: $action -> starting server")
        when (action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED ->
                ServerService.start(context.applicationContext)
        }
    }
}
