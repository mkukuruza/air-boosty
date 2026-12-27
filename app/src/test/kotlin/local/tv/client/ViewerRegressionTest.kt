package local.tv.client

import org.junit.Assert.*
import org.junit.Test

class ViewerRegressionTest {
    private fun post(id: String, kind: Kind = Kind.VIDEO) =
        Card(id,"Title","Author","author","",0,Access.OPEN,kind,0)

    @Test fun onlyConfirmedSessionRefusalPromptsSignInDuringCooldown() {
        val cooldown = RefreshCooldown()
        cooldown.fail(1_000, false)
        assertTrue(cooldown.waiting(1_500, false))
        val temporary = assertThrows(java.io.IOException::class.java) { cooldown.waiting(1_501,true) }
        assertFalse(temporary is LoginRequired)
        assertFalse(cooldown.waiting(31_000,true))
        cooldown.fail(32_000,true)
        assertThrows(LoginRequired::class.java) { cooldown.waiting(32_100,true) }
        cooldown.reset()
        assertFalse(cooldown.waiting(32_101,true))
    }

    @Test fun aNewStreamMayNotReplaceTheStreamThatWasOpened() {
        val original = Video("v","",0,true,emptyList())
        val other = Video("b","",0,true,emptyList())
        fun detail(id: String, vararg videos: Video) = Detail(id,"",Access.OPEN,null,videos.toList())
        assertThrows(Gone::class.java) {
            refreshedVideo(post("a",Kind.LIVE),original,detail("b",original))
        }
        assertThrows(Gone::class.java) {
            refreshedVideo(post("a"),original,detail("a",other))
        }
        assertThrows(NoAccess::class.java) {
            refreshedVideo(post("a"),original,Detail("a","",Access.LOCKED,null,listOf(original)))
        }
        assertSame(original,refreshedVideo(post("a"),original,detail("a",other,original)))
    }

    @Test fun prependingALiveCardAndAppendingDuplicatePostsKeepIndicesValid() {
        val shelf = Shelf()
        val first = post("1")
        shelf.accept(Page("next",listOf(first,post("2"))),false)
        shelf.items = listOf(post("1",Kind.LIVE)) + shelf.items
        shelf.move(1)
        val edited = first.copy(title = "Updated")
        shelf.accept(Page("last",listOf(edited,post("2"),post("3"),post("3"))),true)
        assertEquals(4,shelf.items.size)
        assertEquals(Kind.LIVE,shelf.items[0].kind)
        assertSame(edited,shelf.current)
        shelf.items = shelf.items.drop(1)
        shelf.selected = 0
        shelf.accept(Page("",listOf(edited.copy(access=Access.LOCKED))),true)
        assertEquals(3,shelf.items.size)
        assertEquals(Access.LOCKED,shelf.current!!.access)
    }

    @Test fun reopeningTheSameVideoCoalescesPendingPositions() {
        val queue = ActiveSaves()
        val a = queue.start("one", 0)
        assertEquals(11_000L,queue.record("one",a,11_000,false))
        assertNull(queue.record("one",a,5_000,true))
        val b = queue.start("one", 0)
        assertNotSame(queue.start("other", 0), b)
        assertNull(queue.record("one",b,20_000,true))
        assertEquals(20_000L,queue.finish("one",a,11_000,true))
        assertNull(queue.finish("one",b,20_000,true))
        assertFalse(b.needsSync())
        assertNotSame(b,queue.start("one",20_000))
    }

    @Test fun reopeningAnAcknowledgedPostCanStillSaveASeekToTheBeginning() {
        val queue = ActiveSaves()
        val first = queue.start("item",0)
        assertEquals(30_000L,queue.record("item",first,30_000,true))
        assertNull(queue.finish("item",first,30_000,true))
        val reopened = queue.start("item",0,first)
        assertEquals(30_000L,reopened.current)
        assertNull(queue.record("item",reopened,30_500,false))
        assertEquals(0L,queue.record("item",reopened,0,true))
        assertEquals(0L,queue.start("item",0).current)
    }

    @Test fun nextRetryUsesMonotonicTimeAndKeepsTheLatestPosition() {
        val point = SavePoint(0)
        assertEquals(10_000L, point.update(10_000,false,1L))
        point.completed(10_000,false,2L)
        assertNull(point.update(15_000,false,5_000_000_000L))
        assertEquals(21_000L,point.update(21_000,false,11_000_000_000L))
    }

    @Test fun aFastServerFailureDoesNotTriggerAnUploadEverySecond() {
        val point = SavePoint(0)
        assertEquals(10_000L,point.update(10_000,false))
        assertNull(point.completed(10_000,false))
        assertNull(point.update(11_000,false))
        assertEquals(11_000L,point.update(11_000,true))
    }
}
