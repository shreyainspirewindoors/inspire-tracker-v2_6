package com.inspire.callrecorder

import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale

data class RecordingResult(
    val folderAvailable: Boolean,   // phone-level: is there a readable recording folder at all
    val recordingAvailable: Boolean,// per-call: did we find this call's file
    val status: String,             // ok | recording_not_found | no_recording_folder | google_dialer_private | call_not_connected
    val message: String,
    val file: File?
)

/**
 * Locates the recording written by either a stock OEM dialer or the Google Phone app.
 *
 * Convention-based: each dialer writes to its own folder with its own naming, and paths
 * shift across ROM versions. On most brands Google's Phone app keeps recordings in private
 * storage we can't read; the exception is Xiaomi, where they still land in MIUI/sound_recorder.
 * Extend CANDIDATE_DIRS as new devices show up. Requires all-files access.
 *
 * v2.6 (Samsung fix): besides the fixed list, any folder with "call" in its name directly under
 * the storage root or under Recordings/Music/Sounds/etc. is scanned (Samsung: "Call",
 * "Recordings/Call"); files are matched by modified time OR by the timestamp Samsung puts in the
 * file name (e.g. "Call recording Name_231214_153012.m4a"); and the file is only returned once
 * its size has stopped growing, so a half-written recording is never uploaded.
 */
object RecordingLocator {

    private val AUDIO_EXT = setOf("mp3", "m4a", "amr", "wav", "aac", "3gp", "ogg", "opus", "awb")

    private val CANDIDATE_DIRS = listOf(
        // Xiaomi / MIUI / HyperOS (also where Google dialer lands on Xiaomi)
        "MIUI/sound_recorder/call_rec",
        "MIUI/sound_recorder/call",
        "Recordings/Call",
        // Vivo / Funtouch / OriginOS
        "Recordings/Call Record",
        "Record/Call",
        // Oppo / Realme / ColorOS
        "Music/Recordings/Call Recordings",
        "Recordings/Call Recordings",
        "Record/PhoneRecord",
        // Samsung (One UI 2-5: /Call, One UI 6+: /Recordings/Call)
        "Call",
        "Sounds/Call",
        "Recordings/Call recordings",
        "Samsung/Call",
        // Generic
        "CallRecordings",
        "Call Recordings",
        "PhoneRecord"
    )

    // Parents whose direct sub-folders are scanned for a folder with "call" in the name.
    private val SCAN_PARENTS = listOf(
        "", "Recordings", "Record", "Recorder", "Music", "Sounds", "Sound",
        "Documents", "Samsung", "MIUI/sound_recorder"
    )

    // Samsung / some OEMs put yyMMdd_HHmmss in the file name.
    private val NAME_TS = Regex("(\\d{6})[_-](\\d{6})")

    fun locate(
        callStartMillis: Long,
        durationSec: Long,
        number: String,
        direction: String,
        dialerPackage: String,
        contactName: String = ""
    ): RecordingResult {
        val root = Environment.getExternalStorageDirectory()
        val folders = root?.let { discoverFolders(it) } ?: emptyList()
        val folderAvailable = folders.isNotEmpty()

        // Nothing was recorded for a call that never connected.
        if (durationSec <= 0L || direction == "missed" || direction == "rejected") {
            return RecordingResult(
                folderAvailable, false, "call_not_connected",
                "Call was not connected, so there is nothing to record", null
            )
        }

        if (!folderAvailable) {
            return if (dialerPackage == Config.GOOGLE_DIALER) {
                RecordingResult(
                    false, false, "google_dialer_private",
                    "This phone uses the Google Phone app, which stores recordings privately; no readable folder",
                    null
                )
            } else {
                RecordingResult(
                    false, false, "no_recording_folder",
                    "No call-recording folder found; turn on call recording in the stock dialer",
                    null
                )
            }
        }

        val file = findFile(folders, callStartMillis, durationSec, number, contactName)
        return if (file != null) {
            RecordingResult(true, true, "ok", "Recording found", file)
        } else {
            RecordingResult(
                true, false, "recording_not_found",
                "Folder found but no recording matched this call; check auto-record settings for this number" +
                    " [scanned: ${folders.joinToString { it.name }}]",
                null
            )
        }
    }

    /** Wait until the recording's size stops changing (dialer finished writing it). */
    fun awaitStable(file: File, maxWaitMs: Long = 25_000L) {
        var last = -1L
        var stableCount = 0
        val deadline = System.currentTimeMillis() + maxWaitMs
        while (System.currentTimeMillis() < deadline) {
            val len = file.length()
            if (len > 0 && len == last) {
                stableCount++
                if (stableCount >= 2) return
            } else {
                stableCount = 0
            }
            last = len
            try { Thread.sleep(1500) } catch (e: InterruptedException) { return }
        }
    }

    private fun discoverFolders(root: File): List<File> {
        val found = LinkedHashSet<File>()
        for (rel in CANDIDATE_DIRS) {
            val d = File(root, rel)
            if (d.isDirectory && d.canRead()) found.add(d)
        }
        for (p in SCAN_PARENTS) {
            val parent = if (p.isEmpty()) root else File(root, p)
            val kids = try { parent.listFiles() } catch (e: Exception) { null } ?: continue
            for (k in kids) {
                if (k.isDirectory && k.canRead() && !k.name.startsWith(".") &&
                    k.name.contains("call", ignoreCase = true)
                ) found.add(k)
            }
        }
        return found.toList()
    }

    private fun nameTime(name: String): Long? {
        val m = NAME_TS.find(name) ?: return null
        return try {
            val f = SimpleDateFormat("yyMMddHHmmss", Locale.US)
            f.isLenient = false
            f.parse(m.groupValues[1] + m.groupValues[2])?.time
        } catch (e: Exception) {
            null
        }
    }

    private fun findFile(
        folders: List<File>, callStartMillis: Long, durationSec: Long,
        number: String, contactName: String
    ): File? {
        val callEnd = callStartMillis + durationSec * 1000L
        val windowStart = callStartMillis - 90_000L
        val windowEnd = callEnd + 180_000L
        val digits = number.filter { it.isDigit() }.takeLast(7)
        val nameKey = contactName.trim().lowercase()

        val candidates = mutableListOf<File>()
        for (dir in folders) {
            val files = try {
                dir.walkTopDown().maxDepth(3)
                    .filter { it.isFile && it.extension.lowercase() in AUDIO_EXT }
                    .toList()
            } catch (e: Exception) { emptyList() }
            for (f in files) {
                if (f.length() <= 0L) continue
                val inMtime = f.lastModified() in windowStart..windowEnd
                val inName = nameTime(f.name)?.let { it in (callStartMillis - 120_000L)..(callEnd + 60_000L) } == true
                if (inMtime || inName) candidates.add(f)
            }
        }
        if (candidates.isEmpty()) return null

        return candidates.sortedWith(
            compareByDescending<File> {
                digits.isNotEmpty() && it.name.filter { c -> c.isDigit() }.contains(digits)
            }.thenByDescending {
                nameKey.isNotEmpty() && it.name.lowercase().contains(nameKey)
            }.thenBy { kotlin.math.abs(it.lastModified() - callEnd) }
        ).firstOrNull()
    }
}
