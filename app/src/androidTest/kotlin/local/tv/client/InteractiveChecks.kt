package local.tv.client

import android.app.Instrumentation
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.neovisionaries.ws.client.WebSocketFactory
import java.util.concurrent.atomic.AtomicReference

// Optional local echo server on the emulator's loopback interface. Never use real accounts.
internal fun loopbackChat(): ChatApi {
    val fixture = FixtureChat()
    return object : ChatApi by fixture {
        override fun socket(receive: (String?) -> Unit): ChatSocket {
            val wire = WebSocketFactory().setConnectionTimeout(2500).setSocketTimeout(40_000)
                .createSocket("ws://127.0.0.1:19799/chat")
            return BoostySocket(receive,wire)
        }
    }
}

internal fun verifyLoopback() {
    val state = AtomicReference<ChatSnapshot>()
    val session = ChatSession(ChatTarget("broadcast","room","updates"), loopbackChat(), state::set, {})
    session.start()
    try {
        awaitCondition("live WS subscription") { state.get()?.status == ChatStatus.Online }
        awaitCondition("receive an actual WebSocket frame") { state.get()?.lines?.any { it.id == "10" } == true }
        awaitCondition("resynchronise after deliberate disconnect",16000) {
            state.get()?.status == ChatStatus.Online && state.get()?.lines?.any { it.id == "100" } == true
        }
        awaitCondition("sustained WebSocket with ping",45000) {
            state.get()?.lines?.any { it.id == "500" } == true
        }
        check(state.get().lines.size == 80)
        awaitCondition("server ends broadcast") { state.get()?.status == ChatStatus.Finished }
        check(state.get().lines.isEmpty())
    } finally { session.close() }
}

private fun AccessibilityNodeInfo.find(match: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
    if (match(this)) return this
    for (i in 0 until childCount) getChild(i)?.find(match)?.let { return it }
    return null
}

internal fun Instrumentation.checkConfirmation(api: FixtureChat) {
    val message = "Тест только на эмуляторе"
    val automation = uiAutomation
    fun action(label: String) {
        awaitCondition("chat button $label") {
            val node = automation.rootInActiveWindow?.find { it.isClickable && it.text?.toString()?.equals(label,true) == true }
            node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }
    fun compose() {
        action("Написать")
        awaitCondition("editable message") {
            val input = automation.rootInActiveWindow?.find { it.isEditable }
            input?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT,Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, message)
            }) == true
        }
    }
    compose()
    action("Отмена")
    compose()
    check(api.sent.get() == 0)
    action("Отправить")
    awaitCondition("one confirmed local send") { api.lastMessage == message }
    check(api.sent.get() == 1)
}
