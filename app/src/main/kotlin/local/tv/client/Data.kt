package local.tv.client

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal enum class Access { LOCKED, OPEN, UNKNOWN }
internal enum class Kind { TEXT, VIDEO, LIVE, CHANNEL, AUDIO, PHOTO }

internal data class Metadata(
    val pinned: Boolean = false, val liked: Boolean = false, val scheduled: Boolean = false,
    val sortId: Long = 0, val likes: Long = 0, val comments: Long = 0, val viewers: Long = 0,
    val level: String = "", val rubles: Long = 0, val tags: List<String> = emptyList(),
)

internal data class Card(
    val id: String, val title: String, val author: String, val blog: String,
    val poster: String, val created: Long, val access: Access, val kind: Kind,
    val duration: Long, val meta: Metadata = Metadata(),
) {
    val key = "${if (kind == Kind.LIVE) "live" else "item"}:$id"
    val heading get() = title.ifBlank {

        when (kind) {
            Kind.LIVE -> "Прямой эфир"
            Kind.VIDEO -> "Запись без названия"
            Kind.AUDIO -> "Аудиозапись"
            Kind.PHOTO -> "Фотографии"
            Kind.CHANNEL -> blog
            Kind.TEXT -> "Публикация без названия"
        }
    }
    val link: String get() = if (kind == Kind.LIVE) "https://boosty.to/$blog/streams/video_stream"
        else if (kind == Kind.CHANNEL) "https://boosty.to/$blog" else "https://boosty.to/$blog/posts/$id"
    val availability: String get() = if (access == Access.OPEN) "" else buildString {
        append(meta.level.ifBlank { if (access == Access.UNKNOWN) "Только анонс" else "По подписке" })
        if (meta.rubles>0) append(" · ${meta.rubles} ₽")
    }
}

internal data class Page(val next: String, val cards: List<Card>)
internal data class Tag(val id: String, val title: String)
internal data class Tags(val next: String, val items: List<Tag>)
internal data class Profile(val id: String, val blog: String, val name: String)
internal class Detail(val id: String, val title: String, val access: Access, val poll: Poll?, val parts: List<Part>) {
    val videos get() = parts.filterIsInstance<Video>()
}
internal sealed interface Part
internal class Video(val id: String, val title: String, val timeMs: Long, val live: Boolean, val sources: List<Source>,
                     val chat: ChatTarget? = null): Part {
    // The original post may stay open for several playbacks. A fresh post gets a new Video.
    var progress: PlaybackMark? = null
}
internal class Rich(val text: String, val spans: List<Span>, val end: Boolean, val url: String): Part
internal data class Span(val style: Int, val from: Int, val length: Int)
internal class Image(val url: String): Part
internal class Smile(val name: String, val url: String): Part
internal class FilePart(val title: String, val url: String, val duration: Long, val bytes: Long, val format: String, val audio: Boolean): Part
internal class ClipLink(val title: String, val url: String): Part
internal class Unknown(val kind: String): Part
internal class Source(val kind: String, val url: String)
internal class Rotation(val access: String, val refresh: String, val expiry: Long)
internal class Challenge(val code: String, val method: String, val expiresMs: Long)
internal data class Option(val id: Long, val text: String, val count: Long, val fraction: Long, val chosen: Boolean)
internal data class Poll(val id: String, val title: String, val multiple: Boolean, val finished: Boolean, val total: Long, val options: List<Option>)
internal class Comment(val id: String, val number: Long, val author: String, val replyTo: String, val created: Long,
                       val replyCount: Long, val parts: List<Part>, val replies: Comments)
internal data class Comments(val hasMore: Boolean, val items: List<Comment>)
internal data class Notice(val blog: String, val title: String, val kind: String, val created: Long, val read: Boolean)

internal object Bridge {
    init { System.loadLibrary("feed_core") }
    @JvmStatic private external fun decode(mode: Int, input: ByteArray): ByteArray?
    private fun packet(mode: Int, input: ByteArray) = Packet(decode(mode, input)
        ?: throw IOException("Unexpected response"))

    fun feed(bytes: ByteArray) = packet(0,bytes).page()
    fun posts(bytes: ByteArray) = packet(1,bytes).page()
    fun channels(bytes: ByteArray) = packet(2,bytes).page()
    fun post(bytes: ByteArray, live: Boolean) = packet(if (live) 4 else 3,bytes).detail(live)
    fun live(bytes: ByteArray) = packet(5,bytes).page().cards.firstOrNull()
    fun profile(bytes: ByteArray) = packet(6,bytes).account()
    fun rotation(bytes: ByteArray) = packet(7,bytes).tokens()
    fun search(bytes: ByteArray) = packet(8,bytes).page()
    fun tags(bytes: ByteArray, blog: Boolean) = packet(if (blog) 10 else 9,bytes).tags()
    fun comments(bytes: ByteArray) = packet(11,bytes).conversation()
    fun vote(bytes: ByteArray) = packet(12,bytes).vote()
    fun challenge(bytes: ByteArray) = packet(13,bytes).challenge()
    fun webSession(bytes: ByteArray) = packet(14,bytes).tokens()
    fun notices(bytes: ByteArray) = packet(15,bytes).notices()
    fun blog(bytes: ByteArray) = packet(16,bytes).blog()
}

// Encoded by feed-core. Strings are UTF-8 prefixed by a 32-bit length.
// The decoder only sees data returned by the matching JNI library.
internal class Packet(private val bytes: ByteArray) {
    private val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    private fun text(): String {
        val size = count(b.remaining()-4)
        val start = b.position()
        b.position(start + size)
        return String(bytes, start, size, Charsets.UTF_8)
    }
    private fun count(limit: Int): Int = b.int.also {
        if (it !in 0..limit) throw IOException("Invalid record length")
    }
    private fun flag() = b.get().toInt() != 0
    private fun <T> done(value: T): T {
        if (b.hasRemaining()) throw IOException("Unexpected trailing bytes")
        return value
    }
    private fun meta(): Metadata {
        val f = b.get().toInt()
        return Metadata(f and 1 != 0, f and 2 != 0, f and 4 != 0, b.long,b.long,b.long,b.long,
            text(),b.long,List(count(48)) { text() })
    }
    fun page() = done(Page(text(), List(count(100)) {
        Card(text(), text(), text(), text(), text(), b.long,
            Access.entries[b.get().toInt()], Kind.entries[b.get().toInt()], b.long,meta())
    }))
    private fun part(chat: ChatTarget?): Part = when (val type=b.get().toInt()) {
        0 -> Rich(text(),List(count(256)) { Span(b.int,b.int,b.int) },flag(),text())
        1 -> Image(text())
        2 -> Smile(text(),text())
        3 -> Video(text(),text(),b.long*1000L,flag(),List(count(32)) {Source(text(),text())},chat)
        4,5 -> FilePart(text(),text(),b.long,b.long,text(),type==4)
        6 -> ClipLink(text(),text())
        7 -> Unknown(text())
        else -> throw IOException("Unknown record")
    }
    private fun parts(chat: ChatTarget? = null) = List(count(4096)) { part(chat) }
    private fun poll() = if (!flag()) null else Poll(text(),text(),flag(),flag(),b.long,
        List(count(128)) { Option(b.long,text(),b.long,b.long,flag()) })
    fun detail(live: Boolean) : Detail {
        val id = text()
        val title = text()
        val access = Access.entries[b.get().toInt()]
        val poll = poll()
        val chat = if (live && flag()) ChatTarget(id, text(), text()) else null
        return done(Detail(id, title, access, poll, parts(chat)))
    }
    fun account() = done(Profile(text(),text(),text()))
    fun tokens() = done(Rotation(text(),text(),b.long))
    fun challenge() = done(Challenge(text(),text(),b.long))
    fun tags() = done(Tags(text(),List(count(500)){Tag(text(),text())}.filter {it.id.isNotBlank() && it.title.isNotBlank()}))
    fun vote() = done(poll()) ?: throw IOException("Poll missing")
    private fun thread(nested:Boolean):Comments = Comments(flag(),List(count(100)) {
        Comment(text(),b.long,text(),text(),b.long,b.long,parts(),
            if(nested) thread(false) else Comments(false, emptyList()))
    })
    fun conversation() = done(thread(true))
    fun notices() = done(List(count(100)){Notice(text(),text(),text(),b.long,flag())})
    fun blog():Card {
        val slug = text()
        return done(Card(slug,text(),text(),slug,text(),0,Access.OPEN,Kind.CHANNEL,0))
    }
}
