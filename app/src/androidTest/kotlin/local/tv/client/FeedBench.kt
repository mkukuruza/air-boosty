package local.tv.client

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.FrameMetrics
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Same navigation scenario on the release sources and the candidate. No account or network. */
internal fun Instrumentation.measureFeed() {
    val host = startActivitySync(Intent(targetContext,MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    val thread = HandlerThread("FrameMetrics").apply { start() }
    val events = Handler(thread.looper)
    val drawn = AtomicInteger()
    val layout = LongArray(256)
    val totals = LongArray(256)
    val latencies = LongArray(120)
    var size = 0
    var start = 0L
    var step = -1
    var signal: CountDownLatch? = null
    val callback = Window.OnFrameMetricsAvailableListener { _, metrics, _ ->
        if (size < totals.size) {
            layout[size] = metrics.getMetric(FrameMetrics.DRAW_DURATION)
            totals[size++] = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        }
    }
    val listener = ViewTreeObserver.OnDrawListener {
        val latch = signal ?: return@OnDrawListener
        if (step >= 0) latencies[step] = System.nanoTime() - start
        signal = null
        latch.countDown()
    }
    val idleListener = ViewTreeObserver.OnDrawListener { drawn.incrementAndGet() }
    fun find(root: View): FeedView? {
        if (root is FeedView) return root
        if (root is ViewGroup) for (i in 0 until root.childCount) find(root.getChildAt(i))?.let { return it }
        return null
    }
    lateinit var feed: FeedView
    val cards = (1..180).map { i ->
        Card("id$i","Запись с подробным заголовком и номером $i для теста навигации по ленте", "Канал $i",
            "sample","",1700000000L + i, Access.OPEN, Kind.VIDEO, 600L+i,
            Metadata(likes=i.toLong(), comments=i/3L, tags=listOf("Эфир","Тест")))
    }
    try {
        var ready = false
        awaitCondition("initial view",18000) {
            runOnMainSync { ready = host.panel != null && host.hasWindowFocus() }
            ready
        }
        runOnMainSync {
            host.dismissAll()
            feed = requireNotNull(find(host.window.decorView))
            host.shelf.accept(Page("",cards),false)
            feed.show(host.shelf)
            feed.viewTreeObserver.addOnDrawListener(listener)
        }
        waitForIdleSync()
        val event = KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_DPAD_DOWN)
        fun move(i: Int) {
            val done = CountDownLatch(1)
            runOnMainSync {
                step = i
                signal = done
                start = System.nanoTime()
                feed.onKeyDown(KeyEvent.KEYCODE_DPAD_DOWN,event)
            }
            check(done.await(2,TimeUnit.SECONDS)) { "No frame" }
        }
        repeat(20) { move(-1) }
        runOnMainSync { host.window.addOnFrameMetricsAvailableListener(callback,events) }
        fun allocated() = Debug.getRuntimeStat("art.gc.bytes-allocated")?.toLongOrNull() ?: 0
        val before = allocated()
        val cpu = android.os.Process.getElapsedCpuTime()
        repeat(120) { move(it) }
        val cpuMs = android.os.Process.getElapsedCpuTime() - cpu
        val bytes = allocated() - before
        check(host.shelf.selected == 140)
        waitForIdleSync()
        runOnMainSync {
            host.window.removeOnFrameMetricsAvailableListener(callback)
            feed.viewTreeObserver.removeOnDrawListener(listener)
            feed.viewTreeObserver.addOnDrawListener(idleListener)
        }
        val sync = CountDownLatch(1)
        events.post { sync.countDown() }
        check(sync.await(2,TimeUnit.SECONDS))
        SystemClock.sleep(750) // measured idle interval
        fun stats(values: LongArray, n: Int): String {
            if (n == 0) return "unavailable"
            val ordered = values.copyOf(n).sorted()
            return "${ordered[(n-1)/2]/1000},${ordered[(n*95-1)/100]/1000}"
        }
        val result = "steps=120 frameCount=$size dispatchToDrawUs=${stats(latencies,120)} " +
            "drawUs=${stats(layout,size)} totalUs=${stats(totals,size)} allocBytes=$bytes " +
            "cpuMs=$cpuMs pssKiB=${Debug.getPss()} idleDraws=${drawn.get()}"
        sendStatus(1,Bundle().apply { putString("metrics",result) })
    } finally {
        thread.quitSafely()
        runOnMainSync { host.finish() }
    }
}
