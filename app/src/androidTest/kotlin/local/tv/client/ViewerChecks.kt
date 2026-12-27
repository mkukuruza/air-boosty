package local.tv.client

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import java.net.URL
import java.util.Timer
import kotlin.concurrent.fixedRateTimer

/** Runs in the isolated debug app on an emulator. No credentials are needed or accepted. */
class ViewerChecks : Instrumentation() {
    private lateinit var args: Bundle
    private lateinit var host: MainActivity

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        args = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        try {
            val mode = args.getString("mode") ?: "protocol"
            check(targetContext.packageName.endsWith(".debug"))
            check(!(targetContext.applicationContext as Client).service.hasSession()) {
                "Use a test emulator with no saved session"
            }
            when (mode) {
                "protocol" -> verifyChat()
                "feed" -> measureFeed()
                "public" -> verifyPublic()
                "socket" -> verifyLoopback()
                "live", "recording", "quality", "choices", "editor", "stress", "publicVideo", "lifecycle" -> {
                    val intent = Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    host = startActivitySync(intent) as MainActivity
                    awaitCondition("login screen", 18000) { ui { host.hasWindowFocus() && host.panel != null } }
                    when (mode) {
                        "recording" -> checkRecording()
                        "choices" -> checkChoices()
                        "quality" -> checkQuality()
                        "editor" -> checkEditor()
                        "stress" -> stress()
                        "lifecycle" -> checkBackground()
                        "publicVideo" -> publicRecording()
                        else -> checkLive()
                    }
                }
                else -> error("Invalid test mode")
            }
            finish(Activity.RESULT_OK, Bundle().apply { putString("result","PASS $mode") })
        } catch (failure: Throwable) {
            // Avoid logging server input, URLs, account data or stack trace messages from libraries.
            val location = failure.stackTrace.firstOrNull { it.className.startsWith("local.tv.client") }
            finish(Activity.RESULT_CANCELED, Bundle().apply {
                val reason = if (failure is IllegalStateException && failure.message?.startsWith("Timed out:") == true)
                    failure.message else failure.javaClass.simpleName
                putString("result", "FAIL $reason at ${location?.fileName}:${location?.lineNumber}")
            })
        }
    }

    private fun report(text: String) = sendStatus(1, Bundle().apply { putString("check",text) })

    private fun <T> ui(block: () -> T): T {
        var result: Result<T>? = null
        runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    private fun View.allViews(): Sequence<View> = sequence {
        yield(this@allViews)
        if (this@allViews is ViewGroup) for (index in 0 until childCount) yieldAll(getChildAt(index).allViews())
    }

    private fun state(): String = ui {
        host.window.decorView.allViews().filterIsInstance<PlayerScreen>().firstOrNull()?.health().orEmpty()
    }

    private fun key(code: Int) = ui {
        host.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN,code))
        host.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP,code))
    }

    private fun playing() {
        val first = SystemClock.elapsedRealtime()
        var nextLog = first + 3000
        awaitCondition("decoded moving video and audio", 26000) {
            val s = state()
            if (SystemClock.elapsedRealtime() > nextLog) { report(s); nextLog += 3000 }
            s.contains("playing=true") && !s.contains("frames=0 ") && s.contains("audioHz=48000")
        }
        report(state())
    }

    private val directory get() = File(targetContext.filesDir,"viewer-test")

    @Suppress("DEPRECATION")
    private fun checkLive() {
        val api = FixtureChat()
        val card = Card("broadcast", "Тестовый эфир", "Канал", "fixture", "", 0, Access.OPEN, Kind.LIVE, 0)
        val live = File(directory,"live.m3u8")
        val video = Video("localStream",card.title,0,true,
            listOf(Source("live_hls",Uri.fromFile(live).toString())),api.target)
        val timer = startPlaylist()
        try {
            ui { host.play(card,video,forceInternal=true,chatApi=api) }
            playing()
            check(api.opened.get() == 0 && api.historyReads.get() == 0)
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            awaitCondition("read history") { state().contains("chat=true rows=2") && api.historyReads.get() >= 2 &&
                ui { host.window.decorView.allViews().filterIsInstance<TextView>().any { it.text == ChatStatus.Online.label } } }
            api.post(4)
            awaitCondition("show new message") { state().contains("rows=3") }
            awaitCondition("new row visible without private messages") {
                val text = ui { host.window.decorView.allViews().filterIsInstance<TextView>().map { it.text.toString() }.toList() }
                text.any { it.contains("Сообщение 4") } && text.none { it.contains("Закрыто") }
            }
            report(state())
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitCondition("pause with chat open") { state().contains("playing=false") }
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            playing()
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            awaitCondition("focus chat") { state().contains("chatFocus=true") }
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            awaitCondition("return focus to player") { state().contains("chatFocus=false") }
            key(KeyEvent.KEYCODE_DPAD_LEFT)
            awaitCondition("hide and disconnect") { state().contains("chat=false") && api.closed.get() == 1 }
            key(KeyEvent.KEYCODE_PROG_RED)
            awaitCondition("open with remote shortcut") { api.opened.get() == 2 && state().contains("rows=2") }
            ui { host.onBackPressed() }
            awaitCondition("close chat before video") { state().contains("chat=false") && api.closed.get() == 2 }
            key(KeyEvent.KEYCODE_DPAD_UP)
            awaitCondition("playback settings") { state().contains("menu=true") }
            ui { host.onBackPressed() }
            awaitCondition("menu returns to video") { state().contains("menu=false") }
            check(api.sent.get() == 0)
            report(state())
        } finally { timer.cancel(); ui { host.finish() } }
    }

    private val sampleCard get() = Card("broadcast","Тестовый эфир","Канал","fixture","",0,Access.OPEN,Kind.LIVE,0)
    private fun sampleVideo() = Video("demo","Эфир",0,true,listOf(
        Source("live_hls",Uri.fromFile(File(directory,"live.m3u8")).toString())
    ),ChatTarget("broadcast","room","updates"))

    @Suppress("DEPRECATION")
    private fun checkChoices() {
        val initial = ui { host.settings.external }
        val originalQuality = ui { host.settings.quality }
        val timer = startPlaylist()
        try {
            val card = sampleCard
            val video = sampleVideo()
            val details = Detail(card.id,card.title,Access.OPEN,null,listOf(video))
            fun choose(label: String) = ui {
                val button = host.panel!!.allViews().filterIsInstance<android.widget.Button>().first {
                    it.text.contains(label)
                }
                check(button.performClick())
            }
            val recording = Video("demo", "Запись", 0, false,
                listOf("hls","dash","2160p","1440p","720p").map { Source(it,"https://example.invalid/$it") })
            for ((limit, expected) in listOf(1440 to "1440p", 1080 to "720p", Int.MAX_VALUE to "Авто")) {
                ui { host.settings.quality = limit; host.externalPlayer(card, recording) }
                awaitCondition("external player first choice $expected") {
                    ui { (host.panel?.findFocus() as? TextView)?.text?.startsWith(expected) == true }
                }
                val labels = ui { host.panel!!.allViews().filterIsInstance<android.widget.Button>().map { it.text.toString() }.toList() }
                check(labels == listOf("Авто", "2160p", "1440p", "720p", "Запасной источник", "Назад"))
                report("quality=$limit choices=" + labels.joinToString())
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    checkHandoff(if (expected == "Авто") "hls" else expected)
                } else ui { host.onBackPressed() }
            }
            ui { host.settings.external = true; host.showDetail(card,details) }
            choose("без чата")
            awaitCondition("external sources above internal player") {
                ui { (host.panel?.findFocus() as? TextView)?.text?.startsWith("Авто") == true }
            }
            check(state().isEmpty())
            ui { host.onBackPressed() }
            choose("с чатом")
            playing()
            // No account in this emulator. The real service should reject chat locally.
            awaitCondition("chat declined without credentials") {
                ui { host.window.decorView.allViews().filterIsInstance<TextView>().any { it.text == ChatStatus.Denied.label } }
            }
            check(state().contains("chat=true rows=0"))
        } finally {
            timer.cancel()
            ui { host.settings.external = initial; host.settings.quality = originalQuality; host.finish() }
        }
    }

    // Inspect the test URL at the Android boundary without launching another app.
    @android.annotation.TargetApi(26)
    @Suppress("DEPRECATION")
    private fun checkHandoff(expected: String) {
        var target: Intent? = null
        val monitor = object : ActivityMonitor() {
            override fun onStartActivity(intent: Intent): ActivityResult? {
                if (intent.action != Intent.ACTION_CHOOSER) return null
                target = intent.getParcelableExtra(Intent.EXTRA_INTENT)
                return ActivityResult(Activity.RESULT_CANCELED, null)
            }
        }
        addMonitor(monitor)
        try {
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitCondition("external player handoff $expected") { ui { target != null } }
            val view = checkNotNull(target)
            check(view.action == Intent.ACTION_VIEW && view.dataString == "https://example.invalid/$expected")
            report("handoff=$expected")
        } finally {
            removeMonitor(monitor)
        }
    }

    private fun checkQuality() {
        val initial = ui { host.settings.quality }
        val top = args.getString("top")?.toInt() ?: 720
        val video = Video("", "Запись", 0, false, listOf(
            Source("hls", Uri.fromFile(File(directory, "master.m3u8")).toString())))
        val card = Card("demo", "Запись", "", "", "", 0, Access.OPEN, Kind.VIDEO, 0)
        fun buttons() = host.window.decorView.allViews().filterIsInstance<android.widget.Button>()
            .filter { it.isShown }.toList()
        fun menu(selected: String) {
            key(KeyEvent.KEYCODE_DPAD_UP)
            ui { check(buttons().first { it.text.startsWith("Качество") }.performClick()) }
            val names = listOf("Авто", "${top}p", "360p")
            val expected = names.map { if (it == selected) "✓  $it" else it }
            awaitCondition("quality menu $selected") {
                ui { buttons().map { it.text.toString() } == expected && buttons().all { it.lineCount == 1 } }
            }
            report("menu=" + expected.joinToString())
        }
        try {
            ui { host.settings.quality = Int.MAX_VALUE; host.play(card, video, true) }
            playing()
            var selected = "Авто"
            for (next in listOf("360p", "${top}p", "Авто")) {
                menu(selected)
                ui { check(buttons().first { it.text == next }.performClick()) }
                SystemClock.sleep(600)
                awaitCondition("play $next", 12000) {
                    val status = state()
                    "playing=true" in status && "height=0 " !in status && (next == "Авто" || "height=${next.dropLast(1)} " in status)
                }
                report("selected=$next " + state())
                selected = next
            }
            menu(selected)
        } finally {
            ui { host.settings.quality = initial; host.finish() }
        }
    }

    private fun checkEditor() {
        val timer = startPlaylist()
        val api = FixtureChat()
        try {
            ui { host.play(sampleCard,sampleVideo(),true,true,api) }
            playing()
            awaitCondition("editor ready") { state().contains("rows=2") && api.historyReads.get() >= 2 }
            checkConfirmation(api)
        } finally { timer.cancel(); ui { host.finish() } }
    }

    private fun stress() {
        val timer = startPlaylist()
        val api = FixtureChat()
        try {
            ui { host.play(sampleCard,sampleVideo(),true,false,api) }
            playing()
            var sequence = 100
            for (phase in listOf(false,true,true,false)) {
                if (phase != state().contains("chat=true")) key(KeyEvent.KEYCODE_PROG_RED)
                if (phase) awaitCondition("session ready") { api.historyReads.get() >= 2 && state().contains("chat=true") }
                else awaitCondition("session stopped") { api.closed.get() == api.opened.get() }
                val start = state()
                val startMs = SystemClock.elapsedRealtime()
                val memory = android.os.Debug.getPss()
                val cpu = android.os.Process.getElapsedCpuTime()
                var next = startMs
                while (SystemClock.elapsedRealtime() < startMs + 10000) {
                    if (phase) api.post(sequence++)
                    next += 100
                    Thread.sleep((next - SystemClock.elapsedRealtime()).coerceIn(1,100))
                }
                val end = state()
                report("phase=$phase pssKb=$memory cpuMs=${android.os.Process.getElapsedCpuTime()-cpu} start=$start end=$end")
                check(end.contains("playing=true") && end.contains("chat=$phase"))
                if (phase) check(end.contains("rows=80"))
            }
        } finally {timer.cancel();ui {host.finish()}}
    }

    // Append a real HLS segment every two seconds. No remote media URL is used.
    private fun startPlaylist(): Timer {
        val started = SystemClock.elapsedRealtime()
        fun update() {
            for (size in listOf("640x360","1280x720")) {
                val segment = File(directory,"$size-0.ts")
                check(segment.isFile)
                val file = File(directory,"$size.m3u8")
                val last = 4 + (SystemClock.elapsedRealtime() - started).toInt() / 2000
                val first = (last - 8).coerceAtLeast(0)
                val list = buildString {
                    append("#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-TARGETDURATION:2\n#EXT-X-MEDIA-SEQUENCE:$first\n")
                    for (i in first..last) {
                        if (i > 0 && i % 16 == 0) append("#EXT-X-DISCONTINUITY\n")
                        append("#EXTINF:2.0,\n$size-${i%16}.ts\n")
                    }
                }
                val tmp = File(directory,"$size.tmp")
                tmp.writeText(list)
                check(tmp.renameTo(file))
            }
        }
        update()
        File(directory,"master.m3u8").copyTo(File(directory,"live.m3u8"),overwrite=true)
        return fixedRateTimer("LocalHls",true,2000,2000) { update() }
    }

    private fun checkRecording() {
        val card = Card("local", "Запись", "", "", "", 0, Access.OPEN, Kind.VIDEO, 0)
        val video = Video("",card.title,0,false,listOf(Source("direct",Uri.fromFile(File(directory,"check.mp4")).toString())))
        ui { host.play(card,video,true) }
        playing()
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        awaitCondition("pause VOD") { state().contains("playing=false") }
        key(KeyEvent.KEYCODE_DPAD_RIGHT)
        key(KeyEvent.KEYCODE_DPAD_CENTER)
        playing()
        check(state().contains("chat=false"))
        ui { host.finish() }
    }

    private fun checkBackground() {
        val api = FixtureChat()
        val timer = startPlaylist()
        try {
            ui { host.play(sampleCard,sampleVideo(),true,true,api) }
            playing()
            awaitCondition("active chat before Home") { state().contains("rows=2") && api.opened.get() == 1 }
            check(uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME))
            awaitCondition("stop player and close chat on Home") {
                val s = state()
                s.contains("state=idle") && s.contains("chat=false") && api.closed.get() == 1
            }
            report(state())
            val launch = targetContext.packageManager.getLaunchIntentForPackage(targetContext.packageName)
            requireNotNull(launch)
            targetContext.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            awaitCondition("return to the original Activity", 15000) { ui { host.hasWindowFocus() } }
            playing()
            awaitCondition("only one new chat after resume") { state().contains("rows=2") && api.opened.get() == 2 }
            report(state())
        } finally { timer.cancel(); ui { host.finish() } }
    }

    private fun publicRead(path: String) = URL("https://api.boosty.to/v1/blog/$path").openConnection().run {
        connectTimeout = 7000
        readTimeout = 12000
        useCaches = false
        getInputStream().use { it.limited(2_000_000, -1) }
    }

    // Anonymous opt-in playback of an explicitly selected public test post. No viewer writes.
    private fun publicRecording() {
        val blog = segment(requireNotNull(args.getString("blog")))
        val id = segment(requireNotNull(args.getString("post")))
        val format = Format.valueOf(requireNotNull(args.getString("format")))
        val item = Bridge.post(publicRead("$blog/post/$id?comments_limit=0&reply_limit=0"),false)
        check(item.id == id && item.access == Access.OPEN)
        val video = item.videos.first { !it.live }
        val option = streams(video,720).first { it.format == format }
        val source = Video("", "Проверка",0,false,listOf(option.source))
        val card = Card("demo","Проверка","","","",0,Access.OPEN,Kind.VIDEO,0)
        val started = SystemClock.elapsedRealtime()
        try {
            ui { host.play(card,source,true) }
            awaitCondition("public video and audio", 40000) {
                val s = state()
                if ("error=" in s || "menu=true" in s) {
                    report("format=$format $s")
                    error("Playback unavailable")
                }
                s.contains("playing=true") && !s.contains("frames=0 ") && !s.contains("audioHz=0 ")
            }
            report("format=$format startupMs=${SystemClock.elapsedRealtime()-started} " + state())
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitCondition("pause") { state().contains("playing=false") }
            key(KeyEvent.KEYCODE_DPAD_RIGHT)
            key(KeyEvent.KEYCODE_DPAD_CENTER)
            awaitCondition("resume after seek",20000) {
                val s = state()
                s.contains("playing=true") && (Regex("frames=(\\d+)").find(s)?.groupValues?.get(1)?.toInt() ?: 0) >= 40
            }
            report(state())
        } finally { ui { host.finish() } }
    }

    // Explicit opt-in only. Anonymous GET, no saved response, no playing or reacting to any post.
    private fun verifyPublic() {
        val slug = requireNotNull(args.getString("blog"))
        require(slug.matches(Regex("[a-zA-Z0-9_.-]{1,64}")))
        fun read(path: String) = publicRead(slug + path)
        val page = Bridge.posts(read("/post/?limit=10&comments_limit=0&reply_limit=0"))
        check(page.cards.isNotEmpty())
        val open = page.cards.filter { it.access == Access.OPEN }
        val detail = open.firstOrNull()?.let { card ->
            Bridge.post(read("/post/${segment(card.id)}?comments_limit=0&reply_limit=0"),false).also {
                check(it.id == card.id)
            }
        }
        report("posts=${page.cards.size} open=${open.size} parts=${detail?.parts?.size ?: 0} videos=${detail?.videos?.size ?: 0}")
    }
}
