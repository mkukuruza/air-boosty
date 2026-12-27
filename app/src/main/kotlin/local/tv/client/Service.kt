package local.tv.client

import android.content.Context
import android.os.SystemClock
import android.content.SharedPreferences
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

internal class LoginRequired : IOException()
internal class NoAccess : IOException()
internal class Gone : IOException()
private class HttpError(val status: Int) : IOException()

// Only an explicit server refusal warrants another sign-in. A temporary outage is retryable.
internal class RefreshCooldown {
    private var until = 0L
    private var refused = false
    fun fail(now: Long, permanent: Boolean) {
        until = now + 30_000L
        refused = permanent
    }
    fun reset() { until = 0L }
    fun waiting(now: Long, rejected: Boolean): Boolean {
        if (now >= until) return false
        if (rejected) {
            if (refused) throw LoginRequired()
            throw IOException("Session refresh temporarily unavailable")
        }
        return true
    }
}

internal fun InputStream.limited(max: Int, size: Int = -1, interruptible: Boolean = true): ByteArray {
    if (size > max) throw IOException("Response too large")
    val out = ByteArrayOutputStream(if (size in 1..max) size else 8192)
    val block = ByteArray(16384)
    while (true) {
        if (interruptible && Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val count = read(block)
        if (count < 0) return out.toByteArray()
        if (out.size() + count > max) throw IOException("Response too large")
        out.write(block, 0, count)
    }
}

internal fun subscriptionPages(read: (String) -> Page): List<Card> {
    val blogs = linkedMapOf<String, Card>()
    var offset = 0L
    while (true) {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val page = read("v1/user/subscriptions?limit=100&with_follow=true&offset=$offset")
        for (card in page.cards) blogs[card.blog] = card
        if (page.next.isEmpty()) break
        val next = page.next.toLongOrNull() ?: throw IOException("Invalid subscription offset")
        if (next <= offset) break
        offset = next
    }
    return blogs.values.toList()
}

// A single in-process owner serializes refreshes across feed, playback and progress.
internal class Service(context: Context) {
    internal val prefs: SharedPreferences = context.getSharedPreferences(
        context.packageName + "_preferences", Context.MODE_PRIVATE
    )
    private val refreshLock = Any()
    @Volatile private var identity = 0L
    private val writes = Executors.newSingleThreadExecutor()
    private val progress = ActiveSaves()
    @Volatile private var profileCode = 0
    @Volatile private var feedCode = 0
    @Volatile private var channelsCode = 0
    private val cooldown = RefreshCooldown()
    @Volatile private var account: String? = null

    fun health() = "TV_STATUS profile=$profileCode subscriptions=$channelsCode feed=$feedCode"
    fun hasSession() = !prefs.getString("access_token", null).isNullOrBlank()
    var speed: Float
        get() = prefs.getFloat("preferred_playback_speed", 1f)
        set(value) { prefs.edit().putFloat("preferred_playback_speed", value).apply() }

    private fun request(
        path: String, token: String?, method: String, payload: String? = null,
        device: String? = null, json: Boolean = false
    ): ByteArray {
        val c = URL("https://api.boosty.to/$path").openConnection() as HttpURLConnection
        return try {
            c.connectTimeout = if (method == "GET") 5500 else 9000
            c.readTimeout = 12000
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.requestMethod = method
            c.setRequestProperty("Accept","application/json, text/plain, */*")
            c.setRequestProperty("User-Agent",
                if (device == null) "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
                else "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/146.0.0.0 Safari/537.36")
            if (token != null) c.setRequestProperty("Authorization","Bearer $token")
            if (device != null) {
                c.setRequestProperty("X-App","web")
                c.setRequestProperty("X-Locale","ru_RU")
                c.setRequestProperty("Referer","https://boosty.to/")
                c.setRequestProperty("Origin","https://boosty.to")
                c.setRequestProperty("X-From-Id", device)
            }
            if (payload != null) {
                val body = payload.toByteArray()
                c.doOutput = true
                c.setRequestProperty("Content-Type", if (json) "application/json" else "application/x-www-form-urlencoded")
                c.setFixedLengthStreamingMode(body.size)
                c.outputStream.use { it.write(body) }
            }
            val status = c.responseCode
            when (path.substringBefore('?')) {
                "v1/user/current" -> profileCode = status
                "v1/user/subscriptions" -> channelsCode = status
                "v1/feed/post/" -> feedCode = status
            }
            when (status) {
                204 -> byteArrayOf()
                in 200..299 -> c.inputStream.use {
                    // If a UI request is cancelled, still finish saving an already rotated session.
                    it.limited(2_000_000, c.contentLength, interruptible = path != "oauth/token/")
                }
                else -> {
                    if (method == "POST" && path.endsWith("/video_stream/chat") &&
                        status in setOf(400, 409, 422, 429)) {
                        val response = runCatching { c.errorStream?.use { it.limited(4096, c.contentLength) } }.getOrNull()
                        throw ChatRejected(ChatProtocol.rejection(status, response))
                    }
                    throw HttpError(status)
                }
            }
        } finally { c.disconnect() }
    }

    private fun access(): String =
        prefs.getString("access_token", null)?.takeIf { it.isNotBlank() } ?: throw LoginRequired()

    private fun token(rejected: String? = null, expected: Long = identity): String = synchronized(refreshLock) {
        if (identity != expected) throw LoginRequired()
        val current = access()
        if (rejected != null && current != rejected) return current
        val now = System.currentTimeMillis() / 1000
        val expiry = prefs.getLong("token_expires_at", 0)
        if (rejected == null && (expiry <= 0 || expiry - now > 300)) return current
        val refresh = prefs.getString("refresh_token", null)
        if (refresh.isNullOrBlank()) {
            if (rejected != null) throw LoginRequired()
            return current
        }
        if (cooldown.waiting(SystemClock.elapsedRealtime(), rejected != null)) return current
        val device = prefs.getString("device_id", null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("device_id", it).apply() }
        val body = "grant_type=refresh_token&device_os=web&device_id=${escape(device)}&refresh_token=${escape(refresh)}"
        val result = try {
            Bridge.rotation(request("oauth/token/", null, "POST", body, device)).also {
                if (it.access.isBlank()) throw LoginRequired()
            }
        } catch (e: IOException) {
            if (Thread.currentThread().isInterrupted) throw e
            val refused = e is HttpError && e.status in setOf(400,401,403)
            cooldown.fail(SystemClock.elapsedRealtime(),refused)
            if (rejected == null) return current
            if (refused) throw LoginRequired()
            throw e
        }
        val edit = prefs.edit().putString("access_token", result.access)
        if (result.refresh.isNotBlank()) edit.putString("refresh_token", result.refresh)
        if (result.expiry > 0) edit.putLong("token_expires_at", now + result.expiry)
        else edit.remove("token_expires_at")
        if (!edit.commit()) throw IOException("Session persistence failed")
        cooldown.reset()
        result.access
    }

    fun sessionEpoch() = identity

    internal fun call(path: String, method: String = "GET", payload: String? = null,
                      expected: Long = identity, json: Boolean = false): ByteArray {
        val epoch = expected
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        val initial = token(expected = epoch)
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        fun transport(): ByteArray {
            try { return request(path, initial, method, payload, json = json) }
            catch (error: IOException) {
                if (method != "GET" || (error !is SocketTimeoutException && error !is ConnectException)) throw error
            }
            // Only idempotent reads may repeat after a connection failure.
            Thread.sleep(350)
            return request(path, token(expected = epoch), method, payload, json = json)
        }
        try {
            return try { transport() }
            catch (e: HttpError) {
                if (e.status != 401) throw e
                request(path, token(initial, epoch), method, payload, json = json)
            }
        } catch (e: HttpError) {
            when (e.status) {
                401 -> throw LoginRequired()
                403 -> throw NoAccess()
                404,410 -> throw Gone()
                else -> throw e
            }
        }
    }

    fun deviceId(): String = synchronized(refreshLock) {
        prefs.getString("device_id", null)?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString().also { prefs.edit().putString("device_id", it).apply() }
    }

    fun sendCode(phone: String, again: Boolean): Challenge {
        val id=deviceId()
        val params=linkedMapOf("phone" to phone, "device_os" to "web", "device_id" to id)
        if (again) params["transport"]="gate"
        return Bridge.challenge(request("auth/phone/verification_code/send",null,"POST",form(params),id))
    }

    fun confirmCode(phone: String, challenge: Challenge, code:String): Session {
        val id=deviceId()
        val body=form(mapOf("phone" to phone,"device_os" to "web","device_id" to id,
            "code" to challenge.code,"sms_code" to code))
        val result=Bridge.rotation(request("auth/phone/verification_code/confirm",null,"PUT",body,id))
        val until=if (result.expiry>0) System.currentTimeMillis()/1000+result.expiry else 0L
        return Session(result.access,result.refresh,until,id)
    }

    fun verifyAndAdopt(candidate: Session) {
        val epoch=identity
        val who=Bridge.profile(request("v1/user/current",candidate.access,"GET"))
        if (who.id.isBlank()) throw LoginRequired()
        synchronized(refreshLock) {
            if (epoch!=identity || Thread.currentThread().isInterrupted) throw InterruptedIOException()
            val update=prefs.edit().putString("access_token",candidate.access)
                .putString("device_id",candidate.device.ifBlank { deviceId() })
            if (candidate.refresh.isEmpty()) update.remove("refresh_token")
            else update.putString("refresh_token",candidate.refresh)
            if (candidate.expiresAt>0L) update.putLong("token_expires_at",candidate.expiresAt)
            else update.remove("token_expires_at")
            if (!update.commit()) throw IOException("Session persistence failed")
            identity++
            progress.clear()
            account=who.id
            cooldown.reset()
            channelsCode=0
            feedCode=0
        }
    }

    fun sessionForPairing(): Session = synchronized(refreshLock) {
        if (account == null) throw LoginRequired()
        Session(token(),prefs.getString("refresh_token",null).orEmpty(),
            prefs.getLong("token_expires_at",0),deviceId())
    }

    fun signOut() = synchronized(refreshLock) {
        identity++
        progress.clear()
        account=null
        profileCode=0
        feedCode=0
        channelsCode=0
        cooldown.reset()
        val changes=prefs.edit().remove("access_token").remove("refresh_token")
            .remove("device_id").remove("token_expires_at")
        prefs.all.keys.filter { it.startsWith("resume.") }.forEach { changes.remove(it) }
        if (!changes.commit()) throw IOException("Session removal failed")
    }

    val library = Library(this)
    fun profile(): Profile {
        val epoch = identity
        val user=Bridge.profile(call("v1/user/current",expected=epoch))
        if (user.id.isBlank()) throw LoginRequired()
        synchronized(refreshLock) {
            if (epoch != identity) throw InterruptedIOException()
            account = user.id
        }
        return user
    }

    fun channels(): List<Card> {
        val expected = identity
        return subscriptionPages { path ->
            if (expected != identity) throw InterruptedIOException()
            Bridge.channels(call(path)).also {
                if (expected != identity) throw InterruptedIOException()
            }
        }
    }

    fun live(blog: String): Card? {
        val bytes = call("v1/blog/${segment(blog)}/video_stream")
        return if (bytes.isEmpty()) null else Bridge.live(bytes)?.copy(blog = blog)
    }

    fun liveState(blog: String): Pair<Card, Detail>? {
        val bytes = call("v1/blog/${segment(blog)}/video_stream")
        if (bytes.isEmpty()) return null
        val card = Bridge.live(bytes)?.copy(blog = blog) ?: return null
        val detail = if (!card.meta.scheduled && card.access == Access.OPEN) Bridge.post(bytes, true)
            else Detail(card.id, card.title, card.access, null, emptyList())
        return card to detail
    }

    fun detail(card: Card): Detail {
        val live = card.kind == Kind.LIVE
        val path = "v1/blog/${segment(card.blog)}/" + if (live) "video_stream"
            else "post/${segment(card.id)}?comments_limit=0&reply_limit=0"
        val bytes = call(path)
        if (bytes.isEmpty()) throw Gone()
        val post = Bridge.post(bytes, live)
        if (!live && post.id != card.id) throw Gone()
        return post
    }

    fun heartbeat(blog: String, stop: Boolean) {
        if (blog.isBlank()) return
        val epoch = identity
        if (account == null) return
        writes.execute {
            if (epoch != identity) return@execute
            try {
                call("v1/blog/${segment(blog)}/video_stream/heartbeat/viewer" + if (stop) "?stop=true" else "", "PUT", expected = epoch)
            } catch (_: IOException) { /* Playback must survive transient connectivity loss. */ }
        }
    }

    // Bind network work to this account and compute its storage key once per playback.
    fun track(video: Video): PlaybackMark? {
        val epoch = identity
        val owner = account ?: return null
        if (video.live || video.id.isBlank()) return null
        val previous = video.progress?.takeIf { it.epoch == epoch }
        val key = previous?.key ?: ("resume." + privateKey(owner, video.id))
        val point = progress.start(key,video.timeMs,previous?.point)
        return PlaybackMark(epoch,key,video.id,point).also { video.progress = it }
    }

    fun resume(video: Video): Long {
        if (video.live) return 0
        val owner = account ?: return video.timeMs
        if (video.id.isBlank()) return video.timeMs
        val previous = video.progress?.takeIf { it.epoch == identity }
        val key = previous?.key ?: ("resume." + privateKey(owner, video.id))
        return prefs.getLong(key,previous?.point?.current ?: video.timeMs)
    }

    fun save(mark: PlaybackMark?, position: Long, flush: Boolean) {
        if (mark == null || position < 0 || mark.epoch != identity) return
        val pending = synchronized(progress) {
            if (mark.epoch != identity) return
            val time = progress.record(mark.key,mark.point,position,flush)
            if (time == null && !flush) return
            if (mark.point.needsSync()) prefs.edit().putLong(mark.key, position).apply()
            else prefs.edit().remove(mark.key).apply()
            time
        }
        if (pending != null) transmit(mark,pending)
    }

    private fun transmit(mark: PlaybackMark, time: Long) {
        writes.execute {
            if (mark.epoch != identity) return@execute
            val ok = try {
                call("v1/viewstat/video/${segment(mark.videoId)}/timecode/", "PUT",
                    "time_code=${time / 1000L}", expected = mark.epoch)
                true
            } catch (_: IOException) { false }
            val next = synchronized(progress) {
                if (mark.epoch != identity) return@execute
                val pending = progress.finish(mark.key,mark.point,time,ok)
                if (ok && !mark.point.needsSync() && prefs.getLong(mark.key,-1) == time)
                    prefs.edit().remove(mark.key).apply()
                pending
            }
            if (next != null) transmit(mark,next)
        }
    }
}
