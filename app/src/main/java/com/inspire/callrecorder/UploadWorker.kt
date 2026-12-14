package com.inspire.callrecorder

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

/** Posts one call event (metadata + optional audio) to the CRM webhook. */
class UploadWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {

    override fun doWork(): Result {
        val filePath = inputData.getString(K_FILE)
        val audio = filePath?.let { File(it) }?.takeIf { it.exists() && it.length() > 0 }

        val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
        mapOf(
            "event_id" to inputData.getString(K_EVENT_ID).orEmpty(),
            "device_id" to inputData.getString(K_DEVICE_ID).orEmpty(),
            "saleperson_id" to inputData.getInt(K_SP_ID, -1).toString(),
            "direction" to inputData.getString(K_DIRECTION).orEmpty(),
            "sender" to inputData.getString(K_SENDER).orEmpty(),
            "caller" to inputData.getString(K_CALLER).orEmpty(),
            "receiver" to inputData.getString(K_RECEIVER).orEmpty(),
            "contact_name" to inputData.getString(K_NAME).orEmpty(),
            "sim_slot" to inputData.getInt(K_SIM_SLOT, -1).toString(),
            "sim_subscription_id" to inputData.getInt(K_SIM_SUB, -1).toString(),
            "sim_carrier" to inputData.getString(K_CARRIER).orEmpty(),
            "started_at" to inputData.getLong(K_STARTED_AT, 0L).toString(),
            "duration_sec" to inputData.getLong(K_DURATION, 0L).toString(),
            "call_log_id" to inputData.getLong(K_CALL_LOG_ID, -1L).toString(),
            "dialer_app" to inputData.getString(K_DIALER).orEmpty(),
            "folder_available" to inputData.getBoolean(K_FOLDER_AVAIL, false).toString(),
            "recording_available" to inputData.getBoolean(K_REC_AVAIL, false).toString(),
            "recording_status" to inputData.getString(K_REC_STATUS).orEmpty(),
            "recording_message" to inputData.getString(K_REC_MSG).orEmpty(),
            "has_audio" to (audio != null).toString()
        ).forEach { (k, v) -> builder.addFormDataPart(k, v) }

        audio?.let {
            val mime = when (it.extension.lowercase()) {
                "mp3" -> "audio/mpeg"
                "m4a", "aac" -> "audio/mp4"
                "amr", "awb" -> "audio/amr"
                "wav" -> "audio/wav"
                "ogg", "opus" -> "audio/ogg"
                else -> "application/octet-stream"
            }.toMediaTypeOrNull()
            builder.addFormDataPart("audio", it.name, it.asRequestBody(mime))
        }

        val request = Request.Builder().url(Config.WEBHOOK_URL).post(builder.build()).build()

        return try {
            client.newCall(request).execute().use { resp ->
                when {
                    resp.isSuccessful -> Result.success()
                    resp.code == 429 || resp.code == 408 || resp.code in 500..599 -> Result.retry()
                    else -> Result.failure()
                }
            }
        } catch (e: Exception) {
            Result.retry()
        }
    }

    companion object {
        private val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()

        const val K_EVENT_ID = "event_id"
        const val K_DEVICE_ID = "device_id"
        const val K_SP_ID = "saleperson_id"
        const val K_DIRECTION = "direction"
        const val K_SENDER = "sender"
        const val K_CALLER = "caller"
        const val K_RECEIVER = "receiver"
        const val K_NAME = "contact_name"
        const val K_SIM_SLOT = "sim_slot"
        const val K_SIM_SUB = "sim_sub"
        const val K_CARRIER = "sim_carrier"
        const val K_STARTED_AT = "started_at"
        const val K_DURATION = "duration"
        const val K_CALL_LOG_ID = "call_log_id"
        const val K_DIALER = "dialer_app"
        const val K_FOLDER_AVAIL = "folder_available"
        const val K_REC_AVAIL = "recording_available"
        const val K_REC_STATUS = "recording_status"
        const val K_REC_MSG = "recording_message"
        const val K_FILE = "file_path"

        fun enqueue(ctx: Context, data: Data) {
            val eventId = data.getString(K_EVENT_ID) ?: return
            val req = OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(data)
                .setConstraints(
                    Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx)
                .enqueueUniqueWork("upload_$eventId", ExistingWorkPolicy.KEEP, req)
        }
    }
}
