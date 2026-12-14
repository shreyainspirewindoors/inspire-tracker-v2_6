package com.inspire.callrecorder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import android.telecom.TelecomManager
import androidx.core.content.ContextCompat

data class CallInfo(
    val callLogId: Long,
    val number: String,
    val direction: String,     // incoming | outgoing | missed | rejected | other
    val durationSec: Long,
    val startedAtMillis: Long,
    val cachedName: String?,
    val phoneAccountId: String?,         // raw value; on many phones this is NOT a small int
    val phoneAccountComponent: String?,  // flattened ComponentName of the calling account
    val rawSubscriptionId: Int?,         // OEM 'subscription_id' column when present
    val oemSimSlot: Int? = null          // Samsung 'simnum' column (0/1) when present
)

object CallLogReader {

    private fun hasReadCallLog(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_CALL_LOG) ==
            PackageManager.PERMISSION_GRANTED

    fun latestCall(ctx: Context): CallInfo? {
        if (!hasReadCallLog(ctx)) return null

        // null projection = all columns, so OEM-specific ones (subscription_id) are readable
        // when they exist and simply absent (-1 index) when they don't.
        ctx.contentResolver.query(
            CallLog.Calls.CONTENT_URI, null, null, null, "${CallLog.Calls.DATE} DESC"
        )?.use { c ->
            if (!c.moveToFirst()) return null
            fun str(col: String): String? =
                c.getColumnIndex(col).takeIf { it >= 0 }?.let { c.getString(it) }
            fun lng(col: String): Long =
                c.getColumnIndex(col).takeIf { it >= 0 }?.let { c.getLong(it) } ?: 0L
            return CallInfo(
                callLogId = lng(CallLog.Calls._ID),
                number = str(CallLog.Calls.NUMBER) ?: "",
                direction = directionOf(lng(CallLog.Calls.TYPE).toInt()),
                durationSec = lng(CallLog.Calls.DURATION),
                startedAtMillis = lng(CallLog.Calls.DATE),
                cachedName = str(CallLog.Calls.CACHED_NAME),
                phoneAccountId = str(CallLog.Calls.PHONE_ACCOUNT_ID),
                phoneAccountComponent = str(CallLog.Calls.PHONE_ACCOUNT_COMPONENT_NAME),
                rawSubscriptionId = str("subscription_id")?.toIntOrNull(),
                oemSimSlot = str("simnum")?.toIntOrNull()
            )
        }
        return null
    }

    /** Package name of the phone's current default dialer, or "unknown". */
    fun defaultDialer(ctx: Context): String = try {
        ctx.getSystemService(TelecomManager::class.java)?.defaultDialerPackage ?: "unknown"
    } catch (e: Exception) {
        "unknown"
    }

    private fun directionOf(type: Int): String = when (type) {
        CallLog.Calls.INCOMING_TYPE -> "incoming"
        CallLog.Calls.OUTGOING_TYPE -> "outgoing"
        CallLog.Calls.MISSED_TYPE -> "missed"
        CallLog.Calls.REJECTED_TYPE -> "rejected"
        else -> "other"
    }
}
