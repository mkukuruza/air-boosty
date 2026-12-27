package local.tv.client

import org.junit.Assert.*
import org.junit.Test

class ChatModelTest {
    private fun line(n: Int) = ChatLine("$n","u${n % 2}", "Demo", "Message $n")

    @Test fun historyKeepsOnlyTheLastEightyMessages() {
        val log = ChatLog()
        log.replace(ChatHistory((1..30).map(::line),false))
        for (i in 30..100) log.apply(ChatEvent.Message(line(i)))
        assertEquals((21..100).map { "$it" }, log.snapshot().map { it.id })
        assertFalse(log.apply(ChatEvent.Message(line(92))))
        assertFalse(log.apply(ChatEvent.Message(ChatLine("101","u0","Demo","  "))))
        assertEquals(80,log.size)
    }

    @Test fun moderationAndFreshSnapshotsRemoveOldContent() {
        val log = ChatLog()
        log.replace(ChatHistory((1..6).map(::line),false))
        assertTrue(log.apply(ChatEvent.Delete("3")))
        assertTrue(log.apply(ChatEvent.ClearUser("u0")))
        assertEquals(listOf("1","5"), log.snapshot().map {it.id})
        log.replace(ChatHistory(emptyList(),true))
        assertTrue(log.snapshot().isEmpty())
    }

    @Test fun playerChoicesNeverPromiseExternalChat() {
        val live=Video("x","",0,true,emptyList(),ChatTarget("s","general","status"))
        val noChat=Video("x","",0,true,emptyList())
        val replay=Video("x","",0,false,emptyList())
        assertTrue(videoPlayerLabel(false,live).endsWith("с чатом"))
        assertTrue(videoPlayerLabel(true,live).endsWith("без чата"))
        assertTrue(videoPlayerLabel(false,noChat).endsWith("чат недоступен"))
        assertFalse(videoPlayerLabel(false,replay).contains("чат"))
        assertFalse(videoPlayerLabel(true,replay).contains("чат"))
    }

    @Test fun repeatedNetworkErrorsBackOffWithoutOverflow() {
        assertEquals(listOf(1,2,4,8,16,30,30), (0..6).map(::chatRetrySeconds))
        assertEquals(30,chatRetrySeconds(Int.MAX_VALUE))
    }
}
