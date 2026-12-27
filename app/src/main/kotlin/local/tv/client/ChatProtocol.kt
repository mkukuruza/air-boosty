package local.tv.client

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** JSON frames used by Boosty's Centrifuge endpoint. Binary/video data never enters this decoder. */
internal object ChatProtocol {
    private fun JSONObject.field(key: String): String =
        if (isNull(key)) "" else optString(key).trim()

    // Chat is plain text. Never follow links or load third-party images from a message.
    private fun clean(text: String, limit: Int) = buildString {
        for (c in text) {
            if (length >= limit) break
            when (c) {
                '\r', '\t', '\n' -> append(' ')
                in '\u0000'..'\u001f', in '\u007f'..'\u009f',
                in '\u202a'..'\u202e', in '\u2066'..'\u2069' -> Unit
                else -> append(c)
            }
        }
        if (lastOrNull()?.isHighSurrogate() == true) setLength(length - 1)
    }.trim()

    private fun line(row: JSONObject): ChatLine? {
        if (row.optBoolean("isPrivate") || row.optBoolean("isDeleted")) return null
        val id = row.field("id").takeIf { it.length in 1..160 } ?: return null
        val author = row.optJSONObject("author") ?: row.optJSONObject("user") ?: return null
        val blocks = row.optJSONArray("data") ?: return null
        val text = buildString {
            for (index in 0 until minOf(64, blocks.length())) {
                if (length >= 750) break
                val part = blocks.optJSONObject(index) ?: continue
                when (part.field("type")) {
                    "text", "link" -> {
                        val value = part.opt("content")
                        val content = when {
                            value is JSONArray -> value.optString(0)
                            value !is String -> ""
                            value.trimStart().startsWith("[") -> runCatching {
                                JSONArray(value).optString(0)
                            }.getOrDefault(value)
                            else -> value
                        }
                        append(content.take(750))
                        if (part.field("modificator") == "BLOCK_END") append(' ')
                    }
                    "mention" -> {
                        val name = part.field("name").ifBlank { part.optJSONObject("user")?.field("name").orEmpty() }
                        if (name.isNotBlank()) append("@${name.take(64)}")
                    }
                    "smile" -> append(":${part.field("name").take(48).ifBlank { "смайл" }}:")
                }
            }
        }
        val message = clean(text, 750).ifEmpty { return null }
        val badge = when {
            author.optBoolean("isOwner") -> "Автор"
            author.optBoolean("isChatModerator") -> "Модератор"
            else -> ""
        }
        return ChatLine(id, author.field("id").take(160), clean(author.field("name"), 64).ifBlank { "Зритель" }, message, badge)
    }

    fun history(response: ByteArray): ChatHistory {
        val json = JSONObject(response.toString(Charsets.UTF_8))
        val rows = json.optJSONArray("data") ?: throw IOException("Missing chat history")
        val extra = json.optJSONObject("extra")
        val banned = extra?.optBoolean("isBaned") == true || extra?.optBoolean("isBanned") == true
        val messages = (minOf(80, rows.length()) - 1 downTo 0).mapNotNull { i ->
            rows.optJSONObject(i)?.let(::line)
        }
        val ban = extra?.optJSONObject("banInfo")
        val retryAfter = if (banned && ban?.optBoolean("isByStream") == false)
            ban.optLong("remainingTime").takeIf { it > 0 }?.coerceAtMost(86_400) else null
        return ChatHistory(messages, banned, retryAfter)
    }

    fun checkStream(bytes: ByteArray, target: ChatTarget) {
        if (bytes.isEmpty()) throw Gone()
        val stream = JSONObject(bytes.toString(Charsets.UTF_8))
        if (stream.field("id") != target.streamId || stream.optBoolean("isEnded")) throw Gone()
        if (!stream.optBoolean("isOnline")) throw IOException("Broadcast interrupted")
        if (!stream.optBoolean("hasAccess") || !stream.optBoolean("hasChat")) throw NoAccess()
        if (target.channel.isNotEmpty() && target.channel != stream.field("wsChatChannel")) throw Gone()
    }

    // Only return known errors. Never echo a server response into a toast or a log.
    fun rejection(status: Int, body: ByteArray?): ChatSendResult {
        if (status == 429) return ChatSendResult.Slow
        val error = body?.let { runCatching { JSONObject(it.toString(Charsets.UTF_8)).optString("error") }.getOrNull() }
        return when (error) {
            "send_too_fast" -> ChatSendResult.Slow
            "same_message" -> ChatSendResult.Duplicate
            "message_too_long" -> ChatSendResult.TooLong
            "invalid_param" -> ChatSendResult.Invalid
            else -> ChatSendResult.Unknown
        }
    }

    fun outgoing(text: String): String {
        val value = text.trim()
        require(value.isNotEmpty() && value.length <= CHAT_LIMIT)
        val richText = JSONArray().put(value).put("unstyled").put(JSONArray())
        val item = JSONObject().put("type", "text").put("content", richText.toString()).put("modificator", "")
        return form(mapOf("data" to JSONArray().put(item).toString()))
    }

    fun event(push: JSONObject, target: ChatTarget): ChatEvent? {
        val channel = push.field("channel")
        if (channel.isBlank() || channel != target.channel && channel != target.streamChannel) return null
        val envelope = push.optJSONObject("data")?.optJSONObject("data") ?: return null
        val type = envelope.field("type")
        if (type == "stream_end") return ChatEvent.End
        // Messages have a nested data object. Moderation events carry their IDs alongside type.
        val data = envelope.optJSONObject("data") ?: envelope
        if (channel != target.channel) return null
        return when (type) {
            "message" -> line(data)?.let(ChatEvent::Message)
            "delete_message" -> ChatEvent.Delete(data.field("id"))
            "clean_chat_messages" -> ChatEvent.ClearUser(data.field("userId"))
            else -> null
        }
    }
}
