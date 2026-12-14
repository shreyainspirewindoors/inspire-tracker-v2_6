package com.inspire.callrecorder

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class UserInfo(
    val exists: Boolean,
    val userId: Int,
    val firstName: String,
    val lastName: String,
    val username: String,
    val profileUrl: String,
    val mobile: String,
    val role: String,
    val roleToDisplay: String,
    val fetchLiveLocation: Boolean
) {
    val fullName: String
        get() = listOf(firstName, lastName).filter { it.isNotBlank() }.joinToString(" ")
}

object Api {
    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    /**
     * GET /userexists/?number=<10 digits>. Returns null on any network/parse failure
     * (caller treats null as "couldn't check"), a UserInfo(exists=false) when the API
     * says the number isn't registered, or the populated record when it is.
     */
    fun userExists(rawNumber: String): UserInfo? {
        val number = normalizeNumber(rawNumber)
        if (number.length < 10) return null
        val url = "${Config.USER_EXISTS_URL}?number=$number"
        val req = Request.Builder().url(url).get().build()
        return try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string().orEmpty()
                val j = JSONObject(body)
                UserInfo(
                    exists = j.optBoolean("exists", false),
                    userId = j.optInt("user_id", -1),
                    firstName = j.optString("first_name", ""),
                    lastName = j.optString("last_name", ""),
                    username = j.optString("username", ""),
                    profileUrl = j.optString("profile_url", ""),
                    mobile = j.optString("mobile", ""),
                    role = j.optString("role", ""),
                    roleToDisplay = j.optString("role_to_display", ""),
                    fetchLiveLocation = j.optBoolean("fetch_live_location", false)
                )
            }
        } catch (e: Exception) {
            null
        }
    }

    /** POST /update-live-gps/. Returns true on 2xx. Errors are swallowed (best-effort). */
    fun postGps(salepersonId: Int, latitude: Double, longitude: Double): Boolean {
        val form = FormBody.Builder()
            .add("saleperson_id", salepersonId.toString())
            .add("latitude", latitude.toString())
            .add("longitude", longitude.toString())
            .build()
        val req = Request.Builder().url(Config.GPS_URL).post(form).build()
        return try {
            client.newCall(req).execute().use { it.isSuccessful }
        } catch (e: Exception) {
            false
        }
    }
}
