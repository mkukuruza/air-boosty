package local.tv.client

import com.neovisionaries.ws.client.WebSocket
import com.neovisionaries.ws.client.WebSocketAdapter
import com.neovisionaries.ws.client.WebSocketException
import com.neovisionaries.ws.client.WebSocketFactory
import com.neovisionaries.ws.client.WebSocketFrame
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

internal class ChatWriteRestricted : IOException()
internal class ChatRejected(val result: ChatSendResult) : IOException()

internal interface ChatApi {
    fun socket(receive: (String?) -> Unit): ChatSocket = BoostySocket(receive)
    fun history(): ChatHistory
    fun socketToken(refresh: Boolean): String
    fun subscriptionToken(client: String, channel: String): String
    fun publish(text: String)
}

/** The connection and every write are scoped to the account that opened the player. */
internal class BoostyChat(
    private val service: Service, blog: String, private val target: ChatTarget
) : ChatApi {
    private val stream = "v1/blog/${segment(blog)}/video_stream"
    private val epoch = service.sessionEpoch()

    private fun call(path: String, method: String = "GET", body: String? = null, json: Boolean = false) =
        service.call(path, method, body, expected = epoch, json = json)

    override fun history(): ChatHistory {
        val data = ChatProtocol.history(call("$stream/chat?limit=30"))
        // The history URL belongs to the blog. Check which broadcast owns it before showing it.
        ChatProtocol.checkStream(call(stream), target)
        return data
    }

    override fun socketToken(refresh: Boolean): String {
        val bytes = if (refresh) call("v1/ws/refresh", "POST", "") else call("v1/ws/connect")
        return JSONObject(bytes.toString(Charsets.UTF_8)).getString("token")
    }

    override fun subscriptionToken(client: String, channel: String): String {
        val body = JSONObject().put("client",client).put("channels", JSONArray().put(channel))
        val bytes = call("v1/ws/subscribe", "POST", body.toString(), json = true)
        val rows = JSONObject(bytes.toString(Charsets.UTF_8)).getJSONArray("channels")
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optString("channel") == channel) return row.getString("token")
        }
        throw IOException("Subscription unavailable")
    }

    override fun publish(text: String) {
        // An old player must never send to the next broadcast at the same blog URL.
        ChatProtocol.checkStream(call(stream), target)
        try {
            call("$stream/chat", "POST", ChatProtocol.outgoing(text))
        } catch (_: NoAccess) {
            // A muted viewer can still read. Distinguish that from a revoked stream.
            ChatProtocol.checkStream(call(stream), target)
            throw ChatWriteRestricted()
        }
    }
}

internal interface ChatSocket {
    fun connect()
    fun send(frame: String)
    fun close()
}

/** A separate adapter keeps the transport replaceable. Never send the account bearer over WSS. */
internal class BoostySocket(
    private val receive: (String?) -> Unit,
    wire: WebSocket = WebSocketFactory().setConnectionTimeout(5500).setSocketTimeout(40_000)
        .createSocket("wss://pubsub.boosty.to/connection/websocket")
) : ChatSocket {
    private val socket = wire.addHeader("Origin", "https://boosty.to")
        .setFrameQueueSize(8)
        .addListener(object : WebSocketAdapter() {
            override fun onTextMessage(ws: WebSocket, message: String) = receive(message)
            override fun onError(ws: WebSocket, error: WebSocketException) = receive(null)
            override fun onDisconnected(ws: WebSocket, server: WebSocketFrame?, client: WebSocketFrame?, remote: Boolean) =
                receive(null)
        })

    override fun connect() { socket.connect() }
    override fun send(frame: String) {
        if (!socket.isOpen) throw IOException("Chat disconnected")
        socket.sendText(frame)
    }
    override fun close() { socket.disconnect(1000, "", 500) }
}
