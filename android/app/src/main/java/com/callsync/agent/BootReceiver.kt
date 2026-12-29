package com.callsync.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Resumes the active local sync or local receiver service after device reboot
 * only if the user previously opted in.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = ConsentPrefs(context)
        when {
            prefs.role == ConsentPrefs.ROLE_ADMIN -> LocalServerService.start(context)
            prefs.isPaired && !prefs.syncPaused -> CallSyncService.start(context)
        }
    }
}
