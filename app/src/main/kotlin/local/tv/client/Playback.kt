package local.tv.client

import java.security.MessageDigest
import kotlin.math.abs

internal enum class Format { HLS, DASH, FILE }
internal data class Stream(val format: Format, val height: Int, val source: Source)
internal val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)
internal fun playbackSpeed(live: Boolean, preference: Float) =
    if (live || preference !in 0.5f..3f) 1f else preference

internal fun deviceLimit(live: Boolean, product: String) =
    if (live && product == "tv_hi3751v660") 1080 else Int.MAX_VALUE

internal fun decodeSource(source: Source): Stream? {
    val tag = source.kind
    if (tag.startsWith("live_playback")) return null
    val url = source.url.substringBefore('?').substringBefore('#')
    val format = when {
        tag == "hls" || tag.endsWith("_hls") || tag == "ondemand_hls_live" ||
            url.endsWith(".m3u8", true) -> Format.HLS
        tag == "dash" || tag.endsWith("_dash") || tag == "ondemand_dash_live" ||
            tag == "dash_uni" || tag == "dash_sep" || url.endsWith(".mpd", true) -> Format.DASH
        else -> Format.FILE
    }
    val height = when (tag) {
        "tiny", "mobile", "144p" -> 144
        "lowest", "240p" -> 240
        "low", "360p" -> 360
        "sd", "medium", "480p" -> 480
        "hd", "high", "720p" -> 720
        "full", "fullhd", "full_hd", "1080p" -> 1080
        "quad", "quad_hd", "quadhd", "1440p" -> 1440
        "ultra", "ultra_hd", "ultrahd", "2160p" -> 2160
        "direct", "mp4", "webm" -> 0
        else -> if (format != Format.FILE) 0 else return null
    }
    return Stream(format, height, source)
}

internal fun streams(video: Video, limit: Int): List<Stream> {
    val variants = video.sources.mapNotNull(::decodeSource).distinctBy { it.source.url }
    val allowed = variants.filter { it.height <= limit }.ifEmpty { variants }
    return allowed.sortedWith(compareBy<Stream> { it.format.ordinal }.thenByDescending { it.height })
}

internal fun qualityLabel(height: Int) = if (height == Int.MAX_VALUE) "Авто" else "${height}p"

internal fun sourceLabel(index: Int) = when (index) {
    0 -> "Основной источник"
    1 -> "Запасной источник"
    else -> "Запасной источник $index"
}

internal fun Stream.label() = when {
    format != Format.FILE -> "Авто"
    height > 0 -> qualityLabel(height)
    else -> "Исходный файл"
}

// A post containing a stream must still reload that post. Never switch to the next broadcast.
internal fun refreshedVideo(card: Card, previous: Video, detail: Detail): Video {
    if (detail.access != Access.OPEN) throw NoAccess()
    if (detail.id != card.id) throw Gone()
    return detail.videos.firstOrNull { it.id == previous.id && it.live == previous.live } ?: throw Gone()
}

internal class RetryGate {
    private var attempted = false
    fun tryAutoRetry(): Boolean {
        if (attempted) return false
        attempted = true
        return true
    }
    fun onReady() { attempted = false }
    fun markManualRetry() { attempted = true }
}

// A failed request must not advance the acknowledgement. A newer write supersedes an older one.
internal class SavePoint(initial: Long) {
    @Volatile var current = initial.coerceAtLeast(0)
        private set
    private var acknowledged = current
    private var inFlight: Long? = null
    private var pendingExit = false
    private var retryAfter = 0L

    @Synchronized fun needsSync() = inFlight != null || current / 1000 != acknowledged / 1000

    @Synchronized fun update(position: Long, flush: Boolean, now: Long = System.nanoTime()): Long? {
        if (position < 0) return null
        current = position
        if (inFlight != null) {
            if (flush) pendingExit = true
            return null
        }
        if (!flush && retryAfter != 0L && now - retryAfter < 0L) return null
        if (position / 1000 == acknowledged / 1000 || (!flush && abs(position-acknowledged) < 10_000L)) return null
        inFlight = position
        return position
    }

    @Synchronized fun completed(position: Long, ok: Boolean, now: Long = System.nanoTime()): Long? {
        if (position != inFlight) return null
        if (ok) acknowledged = position
        retryAfter = if (ok) 0L else now + 10_000_000_000L
        inFlight = null
        val force = pendingExit
        pendingExit = false
        if (!force && (!ok || position == current)) return null
        return update(current, force, now)
    }
}

// The writer is single-threaded, but the same recording can be reopened before its PUT returns.
// Keep only pending uploads here. The next opening joins the existing save point.
internal class ActiveSaves {
    private val busy = HashMap<String, SavePoint>()
    @Synchronized fun start(key: String, initial: Long, previous: SavePoint? = null) =
        busy[key] ?: previous ?: SavePoint(initial)
    @Synchronized fun record(key: String, point: SavePoint, position: Long, flush: Boolean): Long? {
        val next = point.update(position, flush)
        if (next != null) busy[key] = point
        return next
    }
    @Synchronized fun finish(key: String, point: SavePoint, time: Long, ok: Boolean): Long? {
        if (busy[key] !== point) return null
        val next = point.completed(time, ok)
        if (next == null) busy.remove(key)
        return next
    }
    @Synchronized fun clear() = busy.clear()
}

internal class PlaybackMark(val epoch: Long, val key: String, val videoId: String, val point: SavePoint)

internal fun privateKey(owner: String, video: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest("$owner\u0000$video".toByteArray())
    return bytes.take(16).joinToString("") { "%02x".format(it) }
}

internal fun prefer(choices:List<Stream>, height:Int):Stream? {
    choices.firstOrNull { it.format != Format.FILE }?.let { return it }
    return choices.firstOrNull{it.height in 1..height} ?: choices.minByOrNull{it.height}
}

internal data class FrameSize(val width:Int,val height:Int)
internal fun videoFrame(w:Int,h:Int,aspect:Float,scale:Scale,zoom:Float):FrameSize {
    val ratio=aspect.takeIf { it.isFinite() && it>0f }?.coerceIn(.1f,10f) ?: (w.toFloat()/h.coerceAtLeast(1))
    val natural=when(scale) {
        Scale.Fit -> minOf(w.toFloat(),h*ratio)
        Scale.Fill -> maxOf(w.toFloat(),h*ratio)
        Scale.Stretch -> w.toFloat()
    }
    val tall=if(scale==Scale.Stretch)h.toFloat() else natural/ratio
    return FrameSize((natural*zoom).toInt().coerceAtLeast(1),(tall*zoom).toInt().coerceAtLeast(1))
}
