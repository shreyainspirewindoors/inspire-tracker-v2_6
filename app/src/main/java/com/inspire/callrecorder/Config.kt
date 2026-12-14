package com.inspire.callrecorder

object Config {
    const val BASE = "https://crm.inspirewindoors.in"

    const val WEBHOOK_URL = "$BASE/api/services/tracker/call_event/"
    const val USER_EXISTS_URL = "$BASE/api/services/tracker/userexists/"   // ?number=<10 digits>
    const val GPS_URL = "$BASE/api/services/tracker/update-live-gps/"      // POST saleperson_id, latitude, longitude

    // GPS ping cadence.
    const val GPS_INTERVAL_MS = 5 * 60 * 1000L

    // Google's dialer keeps recordings in private storage on most brands.
    const val GOOGLE_DIALER = "com.google.android.dialer"
}
