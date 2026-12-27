package local.tv.client

internal const val CHAT_LIMIT = 500

internal enum class ChatSendResult(val hint: String) {
    Sent(""), Slow("Слишком часто. Подождите перед следующей отправкой."),
    Duplicate("Boosty отклонил повтор сообщения. Измените текст или подождите."), TooLong("Сократите сообщение."),
    Invalid("Boosty отклонил текст. Проверьте сообщение."),
    Restricted("Отправка сообщений ограничена."), Unknown("Отправка не подтверждена. Проверьте чат.")
}

/** The server explicitly enabled chat for this live stream. Channels may be absent. */
internal class ChatTarget(val streamId: String, val channel: String, val streamChannel: String)

internal class ChatLine(
    val id: String, val userId: String, val author: String, val text: String, val badge: String = ""
)

internal sealed interface ChatEvent {
    class Message(val line: ChatLine) : ChatEvent
    class Delete(val id: String) : ChatEvent
    class ClearUser(val userId: String) : ChatEvent
    data object End : ChatEvent
}

internal class ChatHistory(val lines: List<ChatLine>, val banned: Boolean, val retryAfterSeconds: Long? = null)

internal enum class ChatStatus(val label: String) {
    Connecting("Подключение…"), Online("В эфире"), Polling("Обновление раз в 5 с"),
    Offline("Нет связи · повторяем"), Denied("Чат недоступен"),
    Finished("Эфир завершён"), Restricted("Только чтение")
}

internal class ChatSnapshot(
    val lines: List<ChatLine>, val status: ChatStatus, val canWrite: Boolean
)

/** All mutations belong to one chat worker. Only immutable snapshots cross to the UI. */
internal class ChatLog {
    private val rows = linkedMapOf<String, ChatLine>()
    val size get() = rows.size
    fun snapshot() = rows.values.toList()

    fun replace(history: ChatHistory) {
        rows.clear()
        for (line in history.lines) append(line)
    }

    private fun append(line: ChatLine): Boolean {
        if (line.id.isBlank() || line.text.isBlank() || line.id in rows) return false
        rows[line.id] = line
        if (rows.size > 80) rows.remove(rows.keys.first())
        return true
    }

    fun apply(event: ChatEvent): Boolean = when (event) {
        is ChatEvent.Message -> append(event.line)
        is ChatEvent.Delete -> rows.remove(event.id) != null
        is ChatEvent.ClearUser -> event.userId.isNotBlank() && rows.values.removeAll { it.userId == event.userId }
        ChatEvent.End -> false
    }
}

internal fun chatRetrySeconds(attempt: Int) = (1 shl attempt.coerceIn(0, 5)).coerceAtMost(30)

internal fun videoPlayerLabel(external: Boolean, video: Video): String {
    val player = if (external) "Внешний плеер" else "Встроенный плеер"
    return when {
        !video.live -> player
        external -> "$player · без чата"
        video.chat != null -> "$player · с чатом"
        else -> "$player · чат недоступен"
    }
}
