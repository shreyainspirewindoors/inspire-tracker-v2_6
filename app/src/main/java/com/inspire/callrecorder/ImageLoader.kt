package com.inspire.callrecorder

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.widget.ImageView
import okhttp3.Request
import java.util.concurrent.Executors

/** Loads a remote profile image into an ImageView. Tiny in-memory cache, no extra deps. */
object ImageLoader {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val cache = HashMap<String, Bitmap>()

    fun load(url: String, into: ImageView, fallbackRes: Int) {
        if (url.isBlank()) {
            into.setImageResource(fallbackRes); return
        }
        cache[url]?.let { into.setImageBitmap(it); return }

        into.setImageResource(fallbackRes)
        into.tag = url
        io.execute {
            val bmp = try {
                val req = Request.Builder().url(url).get().build()
                Api.client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else resp.body?.byteStream()?.use { BitmapFactory.decodeStream(it) }
                }
            } catch (e: Exception) {
                null
            }
            if (bmp != null) {
                cache[url] = bmp
                main.post { if (into.tag == url) into.setImageBitmap(bmp) }
            }
        }
    }
}
