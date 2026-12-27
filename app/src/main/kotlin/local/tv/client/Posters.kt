package local.tv.client

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.net.URL
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection

internal class Posters {
    private val ui = Handler(Looper.getMainLooper())
    private val queue = ThreadPoolExecutor(2, 2, 15, TimeUnit.SECONDS, LinkedBlockingQueue()).apply {
        allowCoreThreadTimeOut(true)
    }
    private val cache = object : LruCache<String, Bitmap>(
        minOf(8 * 1024 * 1024, (Runtime.getRuntime().maxMemory() / 24L).toInt())
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private var generation = 0
    private val successes = AtomicInteger()
    private val failures = AtomicInteger()
    fun stats()="TV_IMAGES decoded=${successes.get()} failed=${failures.get()} bytes=${cache.size()}"
    fun clear() {
        generation++
        cache.evictAll()
        queue.queue.clear()
    }
    fun release() {
        clear()
        queue.shutdownNow()
    }

    inner class Slot(private val changed: () -> Unit) {
        var bitmap: Bitmap? = null
            private set
        private var current = ""
        private var request: Future<*>? = null
        private fun key(url: String, large: Boolean) =
            if (url.isEmpty()) "" else (if (large) "L:" else "S:") + url

        // Called on the UI thread before scheduling a delayed download.
        fun cached(url: String, large: Boolean): Boolean {
            val key = key(url, large)
            val value = cache.get(key) ?: return false
            current = key
            request?.cancel(true)
            request = null
            bitmap = value
            return true
        }

        fun bind(url: String, large: Boolean = false) {
            val key = key(url, large)
            if (key == current && (key.isEmpty() || bitmap != null || request?.isDone != true)) return
            current = key
            if (request?.cancel(true)==true) queue.purge()
            request=null
            bitmap = if (key.isEmpty()) null else cache.get(key)
            if (bitmap != null) {
                changed()
                return
            }
            if (!url.startsWith("https://") || url.length > 16_384) return
            val epoch = generation
            request = queue.submit {
                val result = try { fetch(URL(url), if (large) 896 else 224) }
                    catch (_: java.io.IOException) { null } catch (_: SecurityException) { null }
                if (Thread.currentThread().isInterrupted) return@submit
                if (result == null) {
                    failures.incrementAndGet()
                    return@submit
                }
                successes.incrementAndGet()
                ui.post {
                    if (epoch == generation && current == key) {
                        cache.put(key, result)
                        bitmap = result
                        changed()
                    }
                }
            }
        }
    }

    private fun fetch(url: URL, width: Int): Bitmap? {
        if (!url.protocol.equals("https",true) || url.userInfo != null) return null
        val conn = url.openConnection() as HttpsURLConnection
        val bytes = try {
            conn.useCaches = false
            conn.connectTimeout = 4500
            conn.readTimeout = 5000
            conn.instanceFollowRedirects = true
            if (conn.responseCode != 200) return null
            conn.inputStream.use { it.limited(4_000_000, conn.contentLength) }
        } finally { conn.disconnect() }
        return decodePoster(bytes,width)
    }
}

internal fun decodePoster(bytes:ByteArray,width:Int):Bitmap? {
        if(width<=0) return null
        val opts = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            // Android 12 leaves the field at zero after the bounds-only pass.
            inSampleSize = 1
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth !in 1..16384 || opts.outHeight !in 1..16384) return null
        while (maxOf(opts.outWidth, opts.outHeight) / opts.inSampleSize > maxOf(1, width * 3 / 2)) {
            opts.inSampleSize *= 2
        }
        if (Thread.currentThread().isInterrupted) return null
        opts.inJustDecodeBounds = false
        opts.inPreferredConfig = Bitmap.Config.RGB_565
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
}
