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
    var current = initial.coerceAtLeast(0)
        private set
    private var acknowledged = current
    private var inFlight: Long? = null
    private var pendingExit = false

    @Synchronized fun needsSync() = inFlight != null || current / 1000 != acknowledged / 1000

    @Synchronized fun update(position: Long, flush: Boolean): Long? {
        if (position < 0) return null
        current = position
        if (inFlight != null) {
            if (flush) pendingExit = true
            return null
        }
        if (position / 1000 == acknowledged / 1000 || (!flush && abs(position-acknowledged) < 10_000L)) return null
        inFlight = position
        return position
    }

    @Synchronized fun completed(position: Long, ok: Boolean): Long? {
        if (position != inFlight) return null
        if (ok) acknowledged = position
        inFlight = null
        val force = pendingExit
        pendingExit = false
        if (!force && (!ok || position == current)) return null
        return update(current, force)
    }
}

internal fun privateKey(owner: String, video: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest("$owner\u0000$video".toByteArray())
    return bytes.take(16).joinToString("") { "%02x".format(it) }
}

internal fun merge(old: List<Card>, page: List<Card>): List<Card> {
    val byKey = LinkedHashMap<String, Card>(old.size + page.size)
    for (card in old) byKey[card.key] = card
    for (card in page) byKey[card.key] = card
    return byKey.values.toList()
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
