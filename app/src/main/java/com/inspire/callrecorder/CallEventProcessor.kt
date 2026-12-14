package com.inspire.callrecorder

import android.content.Context
import android.util.Log
import androidx.work.Data
import com.inspire.callrecorder.Prefs.deviceId
import com.inspire.callrecorder.Prefs.isActive
import com.inspire.callrecorder.Prefs.loginNumber
import com.inspire.callrecorder.Prefs.loginSlot
import com.inspire.callrecorder.Prefs.salepersonId
import com.inspire.callrecorder.Prefs.selectedSimSubId
import java.util.UUID
import java.util.concurrent.Executors

/** After a call ends: read log, resolve sender, locate recording, enqueue upload. */
object CallEventProcessor {

    private const val TAG = "CallEventProcessor"
    private val io = Executors.newSingleThreadExecutor()

    // Dialers flush the recording file a few seconds after the call ends; retry a few times.
    // Samsung (One UI) can take 20-40 s to finish writing the file and the call-log row.
    private const val SETTLE_DELAY_MS = 4000L
    private const val RETRIES = 8
    private const val RETRY_GAP_MS = 5000L
    private const val LOG_POLLS = 5
    private const val LOG_POLL_GAP_MS = 2500L

    /** @param liveSlot SIM slot (0/1) detected while the call was in progress; null if unknown. */
    fun handleCallEnded(context: Context, liveSlot: Int? = null) {
        val ctx = context.applicationContext
        if (!ctx.isActive()) { Log.i(TAG, "Inactive — skipping call event"); return }
        val endedAt = System.currentTimeMillis()
        io.execute {
            try {
                Thread.sleep(SETTLE_DELAY_MS)
                var latest = CallLogReader.latestCall(ctx)
                // The call-log row can lag behind the call end; if the newest row is clearly an
                // older call, wait for the real one (but never wait forever).
                var polls = 0
                while (polls < LOG_POLLS && (latest == null ||
                        latest.startedAtMillis + latest.durationSec * 1000L + 90_000L < endedAt)) {
                    Thread.sleep(LOG_POLL_GAP_MS)
                    latest = CallLogReader.latestCall(ctx)
                    polls++
                }
                val call = latest ?: run {
                    Log.w(TAG, "No call log entry"); return@execute
                }

                // Only calls on the REGISTERED SIM slot are sent. The slot comes from the live
                // per-SIM listeners; the call log is only a backup. Never assume.
                val sims = SimManager.activeSims(ctx)
                val loginSlot = ctx.loginSlot().takeIf { it >= 0 }
                    ?: SimManager.effectiveSim(ctx, ctx.selectedSimSubId)?.slotIndex   // pre-2.5 logins
                val callSlot = liveSlot
                    ?: SimManager.resolveCallSub(ctx, call)?.let { SimManager.slotForSubId(ctx, it) }
                    ?: call.oemSimSlot?.takeIf { s -> sims.any { it.slotIndex == s } }   // Samsung 'simnum'
                if (sims.size > 1) {
                    if (callSlot == null) {
                        Log.w(TAG, "Dual SIM, call slot unknown — skipping"); return@execute
                    }
                    if (callSlot != loginSlot) {
                        Log.i(TAG, "Call on slot $callSlot, registered slot $loginSlot — skipping")
                        return@execute
                    }
                }
                val handlingSim = sims.firstOrNull { it.slotIndex == (callSlot ?: loginSlot) }
                    ?: sims.firstOrNull()

                val dialer = CallLogReader.defaultDialer(ctx)

                var result = RecordingLocator.locate(
                    call.startedAtMillis, call.durationSec, call.number, call.direction, dialer,
                    call.cachedName ?: ""
                )
                // Retry only when a folder exists but the file hasn't appeared yet.
                var attempt = 0
                while (result.status == "recording_not_found" && attempt < RETRIES) {
                    Thread.sleep(RETRY_GAP_MS)
                    result = RecordingLocator.locate(
                        call.startedAtMillis, call.durationSec, call.number, call.direction, dialer,
                        call.cachedName ?: ""
                    )
                    attempt++
                }

                // Don't upload a half-written file.
                result.file?.let { RecordingLocator.awaitStable(it) }

                val handlingSub = handlingSim?.subscriptionId ?: ctx.selectedSimSubId
                val auto = SimManager.ownNumber(ctx, handlingSub)
                val login = ctx.loginNumber()
                // The call is on the registered slot, so our side IS the login number.
                val sender = when {
                    login.isBlank() -> auto ?: ""
                    auto != null && normalizeNumber(auto) == login -> auto   // keep phone's format
                    else -> login
                }
                val carrier = SimManager.carrierForSubId(ctx, handlingSub) ?: ""
                val slot = SimManager.slotForSubId(ctx, handlingSub) ?: -1

                val caller: String
                val receiver: String
                if (call.direction == "outgoing") {
                    caller = sender; receiver = call.number
                } else {
                    caller = call.number; receiver = sender
                }

                val data = Data.Builder()
                    .putString(UploadWorker.K_EVENT_ID, UUID.randomUUID().toString())
                    .putString(UploadWorker.K_DEVICE_ID, ctx.deviceId())
                    .putInt(UploadWorker.K_SP_ID, ctx.salepersonId())
                    .putString(UploadWorker.K_DIRECTION, call.direction)
                    .putString(UploadWorker.K_SENDER, sender)
                    .putString(UploadWorker.K_CALLER, caller)
                    .putString(UploadWorker.K_RECEIVER, receiver)
                    .putString(UploadWorker.K_NAME, call.cachedName ?: "")
                    .putInt(UploadWorker.K_SIM_SLOT, slot)
                    .putInt(UploadWorker.K_SIM_SUB, handlingSub)
                    .putString(UploadWorker.K_CARRIER, carrier)
                    .putLong(UploadWorker.K_STARTED_AT, call.startedAtMillis)
                    .putLong(UploadWorker.K_DURATION, call.durationSec)
                    .putLong(UploadWorker.K_CALL_LOG_ID, call.callLogId)
                    .putString(UploadWorker.K_DIALER, dialer)
                    .putBoolean(UploadWorker.K_FOLDER_AVAIL, result.folderAvailable)
                    .putBoolean(UploadWorker.K_REC_AVAIL, result.recordingAvailable)
                    .putString(UploadWorker.K_REC_STATUS, result.status)
                    .putString(UploadWorker.K_REC_MSG, result.message)
                    .apply { result.file?.let { putString(UploadWorker.K_FILE, it.absolutePath) } }
                    .build()

                UploadWorker.enqueue(ctx, data)
                Log.i(TAG, "Enqueued ${call.direction} ${call.number} status=${result.status}")
            } catch (e: Exception) {
                Log.e(TAG, "handleCallEnded failed", e)
            }
        }
    }
}
