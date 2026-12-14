package com.inspire.callrecorder

import android.content.Context
import java.util.UUID

/** Minimal on-device store: SIM choice, per-SIM number, device id, and the logged-in salesperson. */
object Prefs {
    private const val FILE = "call_recorder_prefs"
    private const val K_SIM_SUB_ID = "selected_sim_sub_id"
    private const val K_DEVICE_ID = "device_id"
    private const val K_NUM_PREFIX = "sim_number_"   // + subscriptionId

    // --- logged-in salesperson (from /userexists) ---
    private const val K_SP_ID = "saleperson_id"
    private const val K_LOGIN_NUMBER = "login_number"          // confirmed 10-digit number
    private const val K_FIRST = "first_name"
    private const val K_LAST = "last_name"
    private const val K_USERNAME = "username"
    private const val K_PROFILE_URL = "profile_url"
    private const val K_ROLE_DISPLAY = "role_to_display"
    private const val K_CONFIRM_DATE = "last_confirm_date"     // yyyy-MM-dd
    private const val K_FETCH_GPS = "fetch_live_location"      // per-user, from login
    private const val K_ACTIVE = "active"                      // user's manual on/off switch
    private const val K_LOGIN_SLOT = "login_slot"              // physical SIM slot (0/1) confirmed at login

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Manual master switch. Default false (Inactive) — nothing runs until the user turns it on. */
    fun Context.isActive(): Boolean = sp(this).getBoolean(K_ACTIVE, false)
    fun Context.setActive(on: Boolean) { sp(this).edit().putBoolean(K_ACTIVE, on).apply() }

    /** Whether this salesperson should have live GPS (from the login response). */
    fun Context.fetchLiveLocation(): Boolean = sp(this).getBoolean(K_FETCH_GPS, false)

    /** Physical slot (0 = SIM 1, 1 = SIM 2) of the SIM the user logged in with; -1 if unknown. */
    fun Context.loginSlot(): Int = sp(this).getInt(K_LOGIN_SLOT, -1)

    /** Subscription id of the SIM chosen for recording. -1 = unset. */
    var Context.selectedSimSubId: Int
        get() = sp(this).getInt(K_SIM_SUB_ID, -1)
        set(v) { sp(this).edit().putInt(K_SIM_SUB_ID, v).apply() }

    /** Manually-saved number for a SIM (used only when auto-read fails). "" if none. */
    fun Context.savedNumberFor(subId: Int): String =
        sp(this).getString(K_NUM_PREFIX + subId, "") ?: ""

    fun Context.setSavedNumberFor(subId: Int, number: String) {
        sp(this).edit().putString(K_NUM_PREFIX + subId, number.trim()).apply()
    }

    fun Context.deviceId(): String {
        sp(this).getString(K_DEVICE_ID, null)?.let { return it }
        val id = UUID.randomUUID().toString()
        sp(this).edit().putString(K_DEVICE_ID, id).apply()
        return id
    }

    // ---- login ----

    /** Salesperson id of the confirmed login, or -1 if not logged in. */
    fun Context.salepersonId(): Int = sp(this).getInt(K_SP_ID, -1)

    fun Context.isLoggedIn(): Boolean = salepersonId() != -1

    /** The 10-digit number last confirmed at login, or "". */
    fun Context.loginNumber(): String = sp(this).getString(K_LOGIN_NUMBER, "") ?: ""

    fun Context.firstName(): String = sp(this).getString(K_FIRST, "") ?: ""
    fun Context.lastName(): String = sp(this).getString(K_LAST, "") ?: ""
    fun Context.fullName(): String = listOf(firstName(), lastName()).filter { it.isNotBlank() }.joinToString(" ")
    fun Context.profileUrl(): String = sp(this).getString(K_PROFILE_URL, "") ?: ""
    fun Context.roleToDisplay(): String = sp(this).getString(K_ROLE_DISPLAY, "") ?: ""

    fun Context.lastConfirmDate(): String = sp(this).getString(K_CONFIRM_DATE, "") ?: ""

    fun Context.saveLogin(
        salepersonId: Int, number: String, first: String, last: String,
        username: String, profileUrl: String, roleToDisplay: String, confirmDate: String,
        fetchLiveLocation: Boolean,
        loginSlot: Int
    ) {
        sp(this).edit()
            .putInt(K_SP_ID, salepersonId)
            .putString(K_LOGIN_NUMBER, number.trim())
            .putString(K_FIRST, first)
            .putString(K_LAST, last)
            .putString(K_USERNAME, username)
            .putString(K_PROFILE_URL, profileUrl)
            .putString(K_ROLE_DISPLAY, roleToDisplay)
            .putString(K_CONFIRM_DATE, confirmDate)
            .putBoolean(K_FETCH_GPS, fetchLiveLocation)
            .putInt(K_LOGIN_SLOT, loginSlot)
            .apply()
    }

    /** Mark that identity was re-confirmed today without changing the person. */
    fun Context.setConfirmDate(date: String) {
        sp(this).edit().putString(K_CONFIRM_DATE, date).apply()
    }

    /** Full logout: clears identity and switches off. Used when the user is no longer registered. */
    fun Context.clearLogin() {
        sp(this).edit()
            .remove(K_SP_ID)
            .remove(K_LOGIN_NUMBER)
            .remove(K_FIRST).remove(K_LAST).remove(K_USERNAME)
            .remove(K_PROFILE_URL).remove(K_ROLE_DISPLAY)
            .remove(K_CONFIRM_DATE).remove(K_FETCH_GPS).remove(K_LOGIN_SLOT)
            .putBoolean(K_ACTIVE, false)
            .apply()
    }
}

/** Keep only the last 10 digits, matching what /userexists expects. */
fun normalizeNumber(raw: String): String =
    raw.filter { it.isDigit() }.takeLast(10)
