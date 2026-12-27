package local.tv.client

import android.view.KeyEvent
import org.junit.Assert.*
import org.junit.Test
import java.io.*
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import javax.crypto.AEADBadTagException

class ClientTest {
    @Test fun blogTagsAreNestedUnderPosts() {
        assertEquals("v1/blog/studio/post/tag/", blogTagPath("studio"))
    }

    @Test fun commentsUseOffsetAndPreserveParent() {
        val base = "v1/blog/studio/post/7/comment/?limit=20&reply_limit=2&order=top"
        assertEquals(base, commentPath("studio", "7", null, null))
        assertEquals("$base&offset=23&parent_id=42", commentPath("studio", "7", 23, 42))
    }

    @Test fun voteSendsOneFormEncodedAnswer() {
        assertEquals("answer=1%2C2", voteForm(linkedSetOf(1L, 2L)))
    }

    @Test fun webLoginKeepsValidClientIdAndFallsBackForMalformedCookies() {
        assertEquals("demo-42", webDeviceId(listOf("other=a", "_clientId=demo-42")))
        for (cookies in listOf(emptyList(), listOf("_clientId="), listOf("_clientId=bad value"))) {
            java.util.UUID.fromString(webDeviceId(cookies))
        }
    }

    @Test fun playerOwnsOnePressOfOkAndUpUntilSettingsTakeFocus() {
        for (key in listOf(KeyEvent.KEYCODE_DPAD_CENTER,KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,KeyEvent.KEYCODE_BUTTON_A,KeyEvent.KEYCODE_SPACE)) {
            assertEquals(PlayerKey.Toggle, playerKey(key, KeyEvent.ACTION_DOWN, 0, false))
            assertEquals(PlayerKey.Consumed, playerKey(key, KeyEvent.ACTION_DOWN, 1, false))
            assertEquals(PlayerKey.Consumed, playerKey(key, KeyEvent.ACTION_UP, 0, false))
            assertNull(playerKey(key, KeyEvent.ACTION_DOWN, 0, true))
            assertNull(playerKey(key, KeyEvent.ACTION_UP, 0, true))
        }
        assertEquals(PlayerKey.Settings,playerKey(KeyEvent.KEYCODE_DPAD_UP,KeyEvent.ACTION_DOWN,0,false))
        assertEquals(PlayerKey.Controls,playerKey(KeyEvent.KEYCODE_DPAD_DOWN,KeyEvent.ACTION_DOWN,0,false))
        assertEquals(PlayerKey.Forward,playerKey(KeyEvent.KEYCODE_DPAD_RIGHT,KeyEvent.ACTION_DOWN,10,false))
        for (key in listOf(KeyEvent.KEYCODE_DPAD_UP,KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,KeyEvent.KEYCODE_DPAD_RIGHT))
            assertNull(playerKey(key,KeyEvent.ACTION_DOWN,0,true))
        for (menu in listOf(false,true)) {
            assertNull(playerKey(KeyEvent.KEYCODE_VOLUME_UP,KeyEvent.ACTION_DOWN,0,menu))
            assertNull(playerKey(KeyEvent.KEYCODE_BACK,KeyEvent.ACTION_DOWN,0,menu))
            assertEquals(PlayerKey.Settings,playerKey(KeyEvent.KEYCODE_MENU,KeyEvent.ACTION_DOWN,0,menu))
            assertEquals(PlayerKey.Pause,playerKey(KeyEvent.KEYCODE_MEDIA_PAUSE,KeyEvent.ACTION_DOWN,0,menu))
        }
    }
    @Test fun resumeBeforeTenSecondsAndAfterLostConnection() {
        val point=SavePoint(10_000)
        assertNull(point.update(13_000,false))
        assertEquals(13_000L,point.update(13_000,true))
        assertNull(point.completed(13_000,false))
        assertTrue(point.needsSync())
        assertEquals(13_000L,point.update(13_000,true))
        point.completed(13_000,true)
        assertFalse(point.needsSync())
    }
    @Test fun exitSupersedesPendingUpdateEvenAfterBackwardSeek() {
        val point=SavePoint(0)
        assertEquals(11_000L,point.update(11_000,false))
        assertNull(point.update(5_500,true))
        assertEquals(5_500L,point.completed(11_000,true))
        assertTrue(point.needsSync())
        point.completed(5_500,true)
        assertFalse(point.needsSync())
        assertNull(point.update(5_510,true))
    }
    @Test fun liveRestrictionsAreScopedToTheTargetPlatform() {
        val rare=deviceLimit(true,"tv_hi3751v660")
        assertEquals(1080,rare)
        assertEquals(Int.MAX_VALUE,deviceLimit(false,"tv_hi3751v660"))
        assertEquals(Int.MAX_VALUE,deviceLimit(true,"another"))
        val video=Video("id","",0,true,listOf("quad_hd","live_playback_hls","high","live_hls").map{
            Source(it,"https://example.invalid/$it")
        })
        val onTv=streams(video,rare)
        assertEquals(listOf("live_hls","high"),onTv.map{it.source.kind})
        val only=Video("id","",0,true,video.sources.take(1))
        assertEquals(1440,streams(only,rare).single().height)
        assertEquals(1.0f,playbackSpeed(true,1.5f),0f)
        assertEquals(1.5f,playbackSpeed(false,1.5f),0f)
        assertTrue(downloadable(video).isEmpty())
    }
    @Test fun retryGateResetsAfterReadyForLongLiveStreams() {
        val gate = RetryGate()
        assertTrue(gate.tryAutoRetry())
        assertFalse(gate.tryAutoRetry())
        gate.onReady()
        assertTrue(gate.tryAutoRetry())
        assertFalse(gate.tryAutoRetry())
        gate.onReady()
        gate.markManualRetry()
        assertFalse(gate.tryAutoRetry())
        gate.onReady()
        assertTrue(gate.tryAutoRetry())
    }
    @Test fun liveStreamsExposeHlsAndDashAndDropDvrAndEmpty() {
        val video = Video("98765432101234", "Live", 0, true, listOf(
            Source("live_dash", "https://example.invalid/dash"),
            Source("live_playback_dash", "https://example.invalid/dvr-dash"),
            Source("live_playback_hls", "https://example.invalid/dvr.m3u8"),
            Source("live_hls", "https://example.invalid/live.m3u8"),
            Source("live_cmaf", "https://example.invalid/cmaf"),
        ))
        val all = streams(video, Int.MAX_VALUE)
        assertEquals(listOf(Format.HLS, Format.DASH), all.map { it.format })
        assertEquals(listOf("live_hls", "live_dash"), all.map { it.source.kind })
    }
    @Test fun noDownloadOfAnAdaptiveManifest() {
        val all=listOf(Source("mp4","https://example.invalid/movie.m3u8?session=example"),
            Source("dash","https://example.invalid/playlist"),Source("high","https://example.invalid/a.mp4"))
        assertEquals("high",downloadable(Video("id","",0,false,all)).single().source.kind)
    }
    @Test fun portraitAndWideClipsHaveDistinctFitCropAndStretch() {
        assertEquals(FrameSize(540,1080), videoFrame(1920,1080,.5f,Scale.Fit,1f))
        assertEquals(FrameSize(1920,3840), videoFrame(1920,1080,.5f,Scale.Fill,1f))
        assertEquals(FrameSize(1920,1080), videoFrame(1920,1080,.5f,Scale.Stretch,1f))
        assertEquals(FrameSize(1920,960), videoFrame(1920,1080,2f,Scale.Fit,1f))
    }

    private fun card(i: Int) = Card(i.toString(),"Post $i","channel","c","",i/3L+1L,Access.OPEN,Kind.TEXT,0, Metadata(sortId=i.toLong()))
    @Test fun oldestModeDoesNotReverseSeparatePages() {
        val ordered=(1..87).map(::card)
        val found=mutableListOf<String>()
        var cursor=""
        do {
            val page=chronological(Filter(oldest=true),cursor,50L) { query, token, size ->
                val raw=ordered.asReversed().filter {it.created in query.from!!..query.until!!}
                val skip=token.toIntOrNull() ?: 0
                Page(if(skip+size<raw.size) (skip+size).toString() else "",raw.drop(skip).take(size))
            }
            found.addAll(page.cards.map{it.id})
            cursor=page.next
            assertTrue(found.size<=87)
        } while(cursor.isNotEmpty())
        assertEquals(ordered.map {it.id},found)
    }
    @Test fun focusAndAccessFlagsSurviveOverlappingPages() {
        val shelf=Shelf()
        shelf.accept(Page("repeat",(1..10).map(::card)),false)
        repeat(8){shelf.move(1)}
        val position=shelf.first
        val changed=card(9).copy(access=Access.LOCKED)
        shelf.accept(Page("repeat",listOf(changed,card(11))),true)
        assertEquals("9",shelf.current?.id)
        assertEquals(Access.LOCKED,shelf.current?.access)
        assertEquals(11,shelf.items.size)
        assertEquals(position,shelf.first)
        assertEquals("",shelf.next)
        shelf.accept(Page("",emptyList()),false)
        assertNull(shelf.current)
        assertEquals(0,shelf.first)
    }
    @Test fun filtersEncodeQueryAndUseCorrectAccessFlags() {
        val f=Filter(search="R&D + ТВ",gate=Gate.PURCHASED,tags=listOf(Tag("a","A"),Tag("b","B")))
        val p=f.parameters(false,"next+value",10)
        assertTrue(p.contains("R%26D%20%2B%20%D0%A2%D0%92"))
        assertTrue(p.contains("only_allowed=false&only_bought=true"))
        assertTrue(p.contains("offset=next%2Bvalue"))
        assertTrue(p.contains("tags_ids=a%2Cb"))
        assertTrue(Filter(oldest=true).parameters(true,"",10).contains("order=asc"))
        assertTrue(f.parameters(true,"",10).contains("is_only_allowed=false"))
    }
    @Test fun brokenDownloadRangeCannotCorruptAFile() {
        assertEquals(ByteSlice(500,999,1000),parseRange("bytes 500-999/1000",500,1000))
        for (bad in listOf("bytes 499-999/1000","bytes 500-999/1100","bytes 500-1100/1000","bytes */1000",null)) {
            assertThrows(IOException::class.java){parseRange(bad,500,1000)}
        }
    }
    @Test fun pairingBindsBothEphemeralKeysAndAuthenticatesThePayload() {
        val gen=KeyPairGenerator.getInstance("EC")
        gen.initialize(ECGenParameterSpec("secp256r1"))
        val receiver=gen.generateKeyPair()
        val sender=gen.generateKeyPair()
        val a=PairChannel(receiver,sender.public.encoded,true)
        val b=PairChannel(sender,receiver.public.encoded,false)
        assertEquals(a.matchCode(),b.matchCode())
        val buf=ByteArrayOutputStream()
        b.send(DataOutputStream(buf),"session"){it.writeUTF("тест")}
        val packet=buf.toByteArray()
        assertEquals("тест",a.receive(DataInputStream(packet.inputStream()),"session").readUTF())
        assertThrows(AEADBadTagException::class.java){a.receive(DataInputStream(packet.inputStream()),"done")}
        packet[packet.lastIndex]=(packet.last().toInt() xor 1).toByte()
        assertThrows(AEADBadTagException::class.java){a.receive(DataInputStream(packet.inputStream()),"session")}
        a.forget()
        b.forget()
    }
}
