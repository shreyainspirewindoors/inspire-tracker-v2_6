package com.inspire.callrecorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.inspire.callrecorder.Prefs.isActive

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            "android.intent.action.QUICKBOOT_POWERON" ->
                // Only resume if the user left the app Active before reboot.
                if (context.applicationContext.isActive())
                    CallMonitorService.start(context.applicationContext)
        }
    }
}
