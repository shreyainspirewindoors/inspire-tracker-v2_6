package com.inspire.callrecorder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.content.ComponentName
import android.os.Build
import android.telecom.PhoneAccountHandle
import android.telephony.TelephonyManager
import android.telephony.SubscriptionInfo
import android.telephony.SubscriptionManager
import androidx.core.content.ContextCompat

data class SimSlot(
    val subscriptionId: Int,
    val slotIndex: Int,       // 0-based physical slot
    val carrierName: String,
    val label: String         // "SIM 1 · Airtel"
)

object SimManager {

    private fun granted(ctx: Context, perm: String) =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

    /** Active SIMs ordered by physical slot. Empty if permission missing. */
    fun activeSims(ctx: Context): List<SimSlot> {
        if (!granted(ctx, Manifest.permission.READ_PHONE_STATE)) return emptyList()
        val sm = ctx.getSystemService(SubscriptionManager::class.java) ?: return emptyList()
        val list: List<SubscriptionInfo> = try {
            sm.activeSubscriptionInfoList ?: emptyList()
        } catch (e: SecurityException) {
            emptyList()
        }
        return list.sortedBy { it.simSlotIndex }.map {
            val carrier = it.carrierName?.toString()?.ifBlank { null }
                ?: it.displayName?.toString()?.ifBlank { null } ?: "SIM"
            SimSlot(
                subscriptionId = it.subscriptionId,
                slotIndex = it.simSlotIndex,
                carrierName = carrier,
                label = "SIM ${it.simSlotIndex + 1} · $carrier"
            )
        }
    }

    /** One SIM -> that one. Two -> saved choice, else slot 0. */
    fun effectiveSim(ctx: Context, savedSubId: Int): SimSlot? {
        val sims = activeSims(ctx)
        return when {
            sims.isEmpty() -> null
            sims.size == 1 -> sims.first()
            else -> sims.firstOrNull { it.subscriptionId == savedSubId } ?: sims.first()
        }
    }

    /**
     * Which active SIM handled this call? Returns null if it can't be determined reliably.
     * Tries, in order: the exact Telecom account -> subscription lookup (API 30+), an OEM
     * 'subscription_id' column, then the account id as a plain subscription id. Every answer
     * is validated against the currently active SIMs, so a bogus value can never match.
     */
    fun resolveCallSub(ctx: Context, call: CallInfo): Int? {
        val active = activeSims(ctx)
        val valid = active.map { it.subscriptionId }.toSet()

        // 1) exact: PhoneAccountHandle -> subscription id
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            !call.phoneAccountId.isNullOrBlank() && !call.phoneAccountComponent.isNullOrBlank()
        ) {
            try {
                val cn = ComponentName.unflattenFromString(call.phoneAccountComponent)
                if (cn != null) {
                    val handle = PhoneAccountHandle(cn, call.phoneAccountId)
                    val tm = ctx.getSystemService(TelephonyManager::class.java)
                    val sub = tm?.getSubscriptionId(handle) ?: -1
                    if (sub in valid) return sub
                }
            } catch (e: Exception) { /* fall through */ }
        }
        // 2) OEM column
        call.rawSubscriptionId?.let { if (it in valid) return it }
        // 3) account id is itself a subscription id (some phones)
        call.phoneAccountId?.toIntOrNull()?.let { if (it in valid) return it }
        return null
    }

    fun slotForSubId(ctx: Context, subId: Int): Int? =
        activeSims(ctx).firstOrNull { it.subscriptionId == subId }?.slotIndex

    fun carrierForSubId(ctx: Context, subId: Int): String? =
        activeSims(ctx).firstOrNull { it.subscriptionId == subId }?.carrierName

    /**
     * Try to read the SIM's own MSISDN. Frequently blank because many carriers
     * don't write the number to the SIM -- callers must handle null.
     */
    fun tryReadOwnNumber(ctx: Context, subId: Int): String? {
        if (!granted(ctx, Manifest.permission.READ_PHONE_NUMBERS) &&
            !granted(ctx, Manifest.permission.READ_PHONE_STATE)
        ) return null
        val sm = ctx.getSystemService(SubscriptionManager::class.java) ?: return null
        return try {
            val n = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sm.getPhoneNumber(subId)
            } else {
                @Suppress("DEPRECATION")
                sm.activeSubscriptionInfoList
                    ?.firstOrNull { it.subscriptionId == subId }?.number
            }
            n?.trim()?.ifBlank { null }
        } catch (e: Exception) {
            null
        }
    }

    /** Best available own-number for a SIM: auto-read first, then manually saved. */
    fun ownNumber(ctx: Context, subId: Int): String? {
        tryReadOwnNumber(ctx, subId)?.let { return it }
        val saved = with(Prefs) { ctx.savedNumberFor(subId) }
        return saved.ifBlank { null }
    }
}
