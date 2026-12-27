package local.tv.client

import android.os.SystemClock
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** One live player, one worker, no activity-wide timers. All channel data stays in memory. */
internal class ChatSession(
    private val target: ChatTarget,
    private val api: ChatApi,
    private val render: (ChatSnapshot) -> Unit,
    private val sent: (ChatSendResult) -> Unit,
    private val createSocket: ((String?) -> Unit) -> ChatSocket = api::socket
) {
    private sealed interface Item {
        class Frame(val generation: Int, val value: String?) : Item
        class Connected(val generation: Int, val token: String) : Item
        class Published(val failure: Exception?) : Item
        data object Stop : Item
    }

    private val queue = ArrayBlockingQueue<Item>(48)
    private val worker = Thread(::loop, "LiveChat")
    private val sending = AtomicBoolean()
    private val opening = AtomicBoolean()
    private val messages = ChatLog()
    @Volatile private var running = false
    @Volatile private var socket: ChatSocket? = null
    @Volatile private var generation = 0
    @Volatile private var overflow = false
    @Volatile private var canWrite = false
    private var banned = false
    private var status = ChatStatus.Connecting
    private var retries = 0
    private var refreshToken = false
    private var subscribed = false
    private var nextHistory = 0L
    private var nextConnect = 0L
    private var deadline = Long.MAX_VALUE
    private var nextPing = Long.MAX_VALUE
    private var renew = Long.MAX_VALUE
    private var drawAt = Long.MAX_VALUE
    private var lastDraw = 0L
    private var pingId = 3

    fun start() {
        check(worker.state == Thread.State.NEW)
        running = true
        worker.start()
    }

    fun send(text: String): Boolean {
        val value = text.trim()
        if (!running || !canWrite || value.length !in 1..CHAT_LIMIT || !sending.compareAndSet(false, true)) return false
        // One explicitly confirmed write at a time. A slow POST must not block the ping reader.
        thread(name = "ChatSend") {
            val failure = try {
                if (!running || !canWrite) throw IOException()
                api.publish(value)
                null
            } catch (e: Exception) { e }
            if (running) queue.offer(Item.Published(failure))
        }
        return true
    }

    fun close() {
        running = false
        canWrite = false
        queue.clear()
        // Do not interrupt Service.token() while it is committing a shared OAuth refresh.
        queue.offer(Item.Stop)
        socket?.close()
    }

    private fun now() = SystemClock.elapsedRealtime()

    private fun update(newStatus: ChatStatus) {
        status = newStatus
        drawAt = Long.MAX_VALUE
        if (!running) return
        val readable = status == ChatStatus.Online || status == ChatStatus.Polling
        canWrite = readable && !banned
        lastDraw = now()
        render(ChatSnapshot(messages.snapshot(), if (readable && banned) ChatStatus.Restricted else status, canWrite))
    }

    private fun finish(reason: ChatStatus) {
        messages.replace(ChatHistory(emptyList(), true))
        update(reason)
        running = false
    }

    private fun history() {
        try {
            val data = api.history()
            messages.replace(data)
            banned = data.banned
            update(if (subscribed) ChatStatus.Online else ChatStatus.Polling)
            nextHistory = when {
                !subscribed -> now() + 5000
                banned -> now() + (data.retryAfterSeconds ?: 60L) * 1000
                else -> Long.MAX_VALUE
            }
        } catch (_: Gone) {
            finish(ChatStatus.Finished)
        } catch (_: NoAccess) {
            finish(ChatStatus.Denied)
        } catch (_: LoginRequired) {
            finish(ChatStatus.Denied)
        } catch (_: Exception) {
            nextHistory = now() + 10_000
            update(ChatStatus.Offline)
        }
    }

    private fun connect() {
        if (!opening.compareAndSet(false, true)) {
            nextConnect = now() + 1000
            return
        }
        val id = ++generation
        val refresh = refreshToken
        refreshToken = false
        deadline = Long.MAX_VALUE
        nextConnect = Long.MAX_VALUE
        // DNS, HTTP and TLS may take several seconds. Keep history polling active meanwhile.
        thread(name = "ChatConnect") {
            var wire: ChatSocket? = null
            try {
                val token = api.socketToken(refresh)
                if (!running || generation != id) return@thread
                wire = createSocket { frame ->
                    if (running && generation == id) {
                        val packet = frame?.takeIf { it.length <= 64 * 1024 }
                        // Reserve space for control messages under heavy traffic.
                        if (queue.remainingCapacity() < 4 || !queue.offer(Item.Frame(id, packet))) overflow = true
                    }
                }
                if (!running || generation != id) return@thread
                socket = wire
                wire.connect()
                if (running && generation == id) queue.offer(Item.Connected(id, token))
            } catch (_: Exception) {
                if (running && generation == id) queue.offer(Item.Frame(id, null))
            } finally {
                if (!running || generation != id) wire?.close()
                opening.set(false)
            }
        }
    }

    private fun sendCommand(id: Int, method: Int, params: JSONObject? = null) {
        val command = JSONObject().put("id", id).put("method", method)
        if (params != null) command.put("params", params)
        socket?.send(command.toString())
    }

    private fun disconnect() {
        generation++
        socket?.close()
        socket = null
        subscribed = false
        overflow = false
        nextPing = Long.MAX_VALUE
        deadline = Long.MAX_VALUE
        renew = Long.MAX_VALUE
        nextConnect = now() + 1000L * chatRetrySeconds(retries++)
        if (status == ChatStatus.Online) {
            update(ChatStatus.Polling)
            nextHistory = 0L
        }
    }

    private fun receive(frame: String) {
        for (line in frame.lineSequence()) {
            if (!running || line.isBlank()) continue
            val packet = JSONObject(line)
            val id = packet.optInt("id")
            val result = packet.optJSONObject("result")
            val error = packet.optJSONObject("error")
            // Status notifications are optional. Losing that subscription must not close the chat.
            if (id == 3) continue
            if (error != null) {
                refreshToken = error.optInt("code") == 109
                throw IOException("Subscription rejected")
            }
            if (result?.optBoolean("expires") == true) {
                val seconds = result.optLong("ttl").coerceIn(5L, 86400L)
                renew = minOf(renew, now() + (seconds - 3) * 1000)
            }
            when (id) {
                1 -> {
                    val params = JSONObject().put("channel", target.channel)
                    if (target.channel.startsWith('$')) {
                        val client = result?.getString("client") ?: throw IOException("Missing client")
                        params.put("token", api.subscriptionToken(client, target.channel))
                    }
                    sendCommand(2, 1, params)
                    val other = target.streamChannel
                    if (other.isNotBlank() && other != target.channel && !other.startsWith('$'))
                        sendCommand(3, 1, JSONObject().put("channel", other))
                }
                2 -> {
                    subscribed = true
                    deadline = Long.MAX_VALUE
                    nextPing = now() + 25_000
                    // Catch posts made between the initial history read and subscription.
                    history()
                }
                0 -> {
                    if (!subscribed || result == null) continue
                    if (result.optInt("type") == 3 && result.optString("channel") == target.channel) {
                        // Centrifuge can unsubscribe one channel while leaving the transport open.
                        val retry = result.optJSONObject("data")?.optBoolean("resubscribe") == true
                        disconnect()
                        if (!retry) nextConnect = Long.MAX_VALUE
                        return
                    }
                    val event = ChatProtocol.event(result, target) ?: continue
                    if (event == ChatEvent.End) { finish(ChatStatus.Finished); return }
                    // Render isolated messages promptly, batch a busy room to at most four UI updates/s.
                    if (messages.apply(event) && drawAt == Long.MAX_VALUE) drawAt = maxOf(now(), lastDraw + 250)
                }
                pingId -> {
                    deadline = Long.MAX_VALUE
                    nextPing = now() + 25_000
                    retries = 0
                }
            }
        }
    }

    private fun published(failure: Exception?) {
        sending.set(false)
        when (failure) {
            is Gone -> finish(ChatStatus.Finished)
            is NoAccess, is LoginRequired -> finish(ChatStatus.Denied)
            is ChatWriteRestricted -> {
                banned = true
                nextHistory = now() + 5000
                update(status)
            }
            null -> if (!subscribed) nextHistory = 0
        }
        // A failed POST may have reached the service. Never replay it automatically.
        if (running) sent(when (failure) {
            null -> ChatSendResult.Sent
            is ChatRejected -> failure.result
            is ChatWriteRestricted -> ChatSendResult.Restricted
            else -> ChatSendResult.Unknown
        })
    }

    private fun loop() {
        if (target.channel.isBlank()) nextConnect = Long.MAX_VALUE
        try {
            while (running) {
                try {
                    if (now() >= nextHistory) history()
                    if (!running) break
                    if (now() >= drawAt) update(status)
                    if (overflow || now() >= deadline || now() >= renew) {
                        refreshToken = now() >= renew
                        disconnect()
                    }
                    if (now() >= nextConnect && status != ChatStatus.Offline) connect()
                    if (!running) break
                    if (now() >= nextPing) {
                        sendCommand(++pingId, 7)
                        nextPing = Long.MAX_VALUE
                        deadline = now() + 5000
                    }
                    val retry = if (status == ChatStatus.Offline) Long.MAX_VALUE else nextConnect
                    val wake = minOf(nextHistory, retry, deadline, nextPing, renew, drawAt)
                    when (val item = queue.poll((wake - now()).coerceAtLeast(0), TimeUnit.MILLISECONDS)) {
                        null -> Unit
                        Item.Stop -> break
                        is Item.Published -> published(item.failure)
                        is Item.Connected -> if (item.generation == generation) {
                            deadline = now() + 10_000
                            sendCommand(1, 0, JSONObject().put("token", item.token))
                        }
                        is Item.Frame -> if (item.generation == generation) {
                            if (item.value == null) disconnect() else receive(item.value)
                        }
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Exception) {
                    disconnect()
                }
            }
        } finally {
            running = false
            canWrite = false
            generation++
            socket?.close()
            socket = null
            queue.clear()
        }
    }
}
