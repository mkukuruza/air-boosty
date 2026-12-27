package local.tv.client

import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal fun awaitCondition(description: String, ms: Long = 8000, ready: () -> Boolean) {
    val end = SystemClock.elapsedRealtime() + ms
    while (!ready()) {
        check(SystemClock.elapsedRealtime() < end) { "Timed out: $description" }
        Thread.sleep(45)
    }
}

internal class FixtureChat : ChatApi {
    val opened = AtomicInteger()
    val retried = CountDownLatch(1)
    val closed = AtomicInteger()
    val historyReads = AtomicInteger()
    val sent = AtomicInteger()
    @Volatile var restrictedPost = false
    @Volatile var slowConnect: CountDownLatch? = null
    @Volatile var incoming: ((String?) -> Unit)? = null
    @Volatile var fail = false
    @Volatile var denied = false
    @Volatile var banned = false
    @Volatile var refreshed = false
    @Volatile var expired = false
    @Volatile var lastMessage = ""
    val target = ChatTarget("broadcast", "room", "updates")

    private fun row(id: Int, text: String) = JSONObject().put("id", id)
        .put("author", JSONObject().put("id", id % 2).put("name", "Зритель $id"))
        .put("data", JSONArray().put(JSONObject().put("type","text")
            .put("content", JSONArray().put(text).put("unstyled").put(JSONArray()).toString())))

    override fun history(): ChatHistory {
        historyReads.incrementAndGet()
        if (denied) throw NoAccess()
        val rows = JSONArray().put(row(3, "Закрыто").put("isPrivate",true))
            .put(row(2, "Вторая строка")).put(row(1, "Первая строка"))
        val result = JSONObject().put("data", rows).put("extra", JSONObject().put("isBaned", banned))
        return ChatProtocol.history(result.toString().toByteArray())
    }

    override fun socketToken(refresh: Boolean): String {
        refreshed = refresh
        return if (refresh) "renewed" else "fixture"
    }

    override fun subscriptionToken(client: String, channel: String): String = error("Unexpected private channel")

    override fun publish(text: String) {
        sent.incrementAndGet()
        if (restrictedPost) throw NoAccess()
        lastMessage = text
    }

    fun post(id: Int) = push("message", row(id,"Сообщение $id"))
    fun push(type: String, data: JSONObject = JSONObject()) {
        val event = if (type == "message") JSONObject().put("type",type).put("data",data) else data.put("type",type)
        val push = JSONObject().put("channel","room").put("data",JSONObject().put("data",event))
        incoming?.invoke(JSONObject().put("result",push).toString())
    }

    override fun socket(receive: (String?) -> Unit): ChatSocket = object : ChatSocket {
        private var done = false
        override fun connect() {
            if (opened.incrementAndGet() > 1) retried.countDown()
            slowConnect?.await(10, TimeUnit.SECONDS)
            if (fail) throw java.io.IOException()
            incoming = receive
        }
        override fun close() {
            if (!done) closed.incrementAndGet()
            done = true
        }
        override fun send(frame: String) {
            val packet = JSONObject(frame)
            val id = packet.getInt("id")
            val reply = JSONObject().put("id",id)
            val params = packet.optJSONObject("params")
            when (packet.getInt("method")) {
                0 -> {
                    if (expired && requireNotNull(params).getString("token") != "renewed") {
                        receive(reply.put("error",JSONObject().put("code",109)).toString())
                        return
                    }
                    check(requireNotNull(params).getString("token") in setOf("fixture", "renewed"))
                }
                1 -> check(requireNotNull(params).getString("channel") in setOf("room","updates"))
                7 -> Unit
                else -> error("Unexpected chat command")
            }
            receive(reply.put("result",JSONObject().put("client","local")).toString())
        }
    }
}

internal fun verifyChat() {
    // The release JNI parser and Kotlin decoder must agree on every field, even if chat is disabled.
    fun stream(access: Boolean, enabled: Boolean): Detail {
        val json = """{"id":"live","isOnline":true,"hasAccess":$access,"hasChat":$enabled,
        "wsChatChannel":"room","wsStreamChannel":"updates","data":[{"type":"ok_stream","vid":"test",
        "playerUrls":[{"type":"live_hls","url":"https://example.invalid/play.m3u8"}]}]}"""
        return Bridge.post(json.toByteArray(),true)
    }
    check(stream(false,true).videos.isEmpty())
    check(stream(true,false).videos.single().chat == null)
    val video = stream(true,true).videos.single()
    check(video.live && video.chat?.channel == "room" && video.chat?.streamId == "live")

    val current = JSONObject().put("id","live").put("isOnline",true).put("hasAccess",true)
        .put("hasChat",true).put("wsChatChannel","room")
    fun verifyTarget() = ChatProtocol.checkStream(current.toString().toByteArray(), requireNotNull(video.chat))
    verifyTarget()
    current.put("id","different")
    check(runCatching { verifyTarget() }.exceptionOrNull() is Gone)
    current.put("id","live").put("hasChat",false)
    check(runCatching { verifyTarget() }.exceptionOrNull() is NoAccess)
    current.put("hasChat",true).put("hasAccess",false)
    check(runCatching { verifyTarget() }.exceptionOrNull() is NoAccess)
    current.put("hasAccess",true).put("isOnline",false)
    val drop = runCatching { verifyTarget() }.exceptionOrNull()
    check(drop is java.io.IOException && drop !is Gone)
    val ban = ChatProtocol.history("""{"data":[],"extra":{"isBaned":true,"banInfo":{"remainingTime":6}}}""".toByteArray())
    check(ban.banned && ban.retryAfterSeconds == 6L)
    check(ChatProtocol.rejection(400, """{"error":"same_message"}""".toByteArray()) == ChatSendResult.Duplicate)
    check(ChatProtocol.rejection(429,null) == ChatSendResult.Slow)
    check(ChatProtocol.rejection(400, "unexpected".toByteArray()) == ChatSendResult.Unknown)
    val sample = "Проверка + 5% & \"цитата\""
    val body = ChatProtocol.outgoing(sample)
    val part = JSONArray(URLDecoder.decode(body.removePrefix("data="),"UTF-8")).getJSONObject(0)
    check(body.startsWith("data=") && part.getString("type") == "text")
    check(JSONArray(part.getString("content")).getString(0) == sample)

    val api = FixtureChat().apply { expired = true }
    val state = java.util.concurrent.atomic.AtomicReference<ChatSnapshot>()
    val ack = CountDownLatch(1)
    val session = ChatSession(api.target,api,state::set,{ if (it == ChatSendResult.Sent) ack.countDown() })
    check(!session.send(sample))
    session.start()
    try {
        awaitCondition("refresh expired session") { state.get()?.status == ChatStatus.Online }
        check(api.refreshed && api.opened.get() == 2)
        check(state.get().lines.map { it.id } == listOf("1","2"))
        api.push("stream_online_status", JSONObject().put("isOnline",false))
        api.post(4)
        api.post(4)
        awaitCondition("receive one copy") { state.get().lines.size == 3 }
        api.push("delete_message",JSONObject().put("id",2))
        api.push("clean_chat_messages",JSONObject().put("userId",1))
        awaitCondition("moderation") { state.get().lines.map { it.id } == listOf("4") }
        check(session.send(sample))
        check(ack.await(2,TimeUnit.SECONDS))
        check(api.sent.get() == 1 && api.lastMessage == sample)
        api.incoming?.invoke(null)
        awaitCondition("reconnect") { api.opened.get() >= 3 && state.get()?.status == ChatStatus.Online }
        api.push("stream_end")
        awaitCondition("stop and clear") { state.get()?.status == ChatStatus.Finished }
        check(state.get().lines.isEmpty() && !session.send(sample))
    } finally { session.close() }

    val blocked = FixtureChat().apply { denied = true }
    val second = ChatSession(blocked.target,blocked,state::set,{error("Unwanted send")})
    second.start()
    try {
        awaitCondition("history access denied") { state.get()?.status == ChatStatus.Denied }
        check(blocked.opened.get() == 0 && !second.send(sample))
    } finally { second.close() }

    val offline = FixtureChat().apply { fail = true; banned = true }
    val third = ChatSession(offline.target,offline,state::set,{error("Unwanted send")})
    third.start()
    try {
        awaitCondition("failed socket with read-only history") { offline.closed.get() >= 1 }
        check(state.get().status == ChatStatus.Restricted && !third.send(sample))
    } finally { third.close() }
    // A previously scheduled retry must never run after leaving the player.
    check(!offline.retried.await(1400,TimeUnit.MILLISECONDS))
    check(offline.opened.get() == 1)

    val removed = FixtureChat().apply { restrictedPost = true }
    val fourth = ChatSession(removed.target,removed,state::set,{})
    fourth.start()
    try {
        awaitCondition("connected before access changed") { state.get()?.status == ChatStatus.Online }
        check(fourth.send(sample))
        awaitCondition("revoke chat during confirmed send") { state.get()?.status == ChatStatus.Denied }
        check(state.get().lines.isEmpty() && !fourth.send(sample))
    } finally { fourth.close() }

    val blockedConnect = CountDownLatch(1)
    val slow = FixtureChat().apply { slowConnect = blockedConnect }
    val fifth = ChatSession(slow.target,slow,state::set,{})
    fifth.start()
    try {
        awaitCondition("history available before socket") { slow.opened.get() == 1 && state.get()?.status == ChatStatus.Polling }
        check(fifth.send(sample))
        awaitCondition("HTTP send while socket is pending", 3000) { slow.lastMessage == sample }
        awaitCondition("refresh fallback history") { slow.historyReads.get() >= 2 }
        blockedConnect.countDown()
        awaitCondition("switch to live updates") { state.get()?.status == ChatStatus.Online }
        slow.incoming?.invoke("""{"result":{"type":3,"channel":"room","data":{"resubscribe":false}}}""")
        awaitCondition("server ended subscription") { state.get()?.status == ChatStatus.Polling && slow.closed.get() > 0 }
    } finally {
        blockedConnect.countDown()
        fifth.close()
    }
}
