package dev.wasl

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Starts syncing again after a reboot or an app update, once the phone has been paired. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs.key(context) != null) context.startForegroundService(Intent(context, SyncService::class.java))
    }
}
