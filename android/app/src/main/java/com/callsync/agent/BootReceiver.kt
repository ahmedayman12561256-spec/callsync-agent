package com.callsync.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Resumes the visible sync service after reboot only if the user has active consent.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val prefs = ConsentPrefs(context)
        if (prefs.isPaired && !prefs.syncPaused) {
            CallSyncService.start(context)
        }
    }
}
