package com.inspire.callrecorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.inspire.callrecorder.Prefs.isActive

/**
 * PHONE_STATE is exempt from implicit-broadcast limits, so this static receiver fires
 * even after the app is removed from Recents. It just ensures the monitor service is up
 * (only while Active); the service's own listener does the state tracking.
 */
class CallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "android.intent.action.PHONE_STATE" &&
            context.applicationContext.isActive()
        ) {
            CallMonitorService.start(context.applicationContext)
        }
    }
}
