package local.tv.client

import android.Manifest
import android.app.Activity
import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import androidx.media3.common.util.Log
import java.io.FileDescriptor
import java.io.PrintWriter
import java.util.concurrent.Executors
import java.util.concurrent.Future

class Client : Application() {
    internal val service by lazy { Service(this) }
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onCreate() {
        super.onCreate()
        Log.setLogLevel(Log.LOG_LEVEL_OFF)
    }
}

class MainActivity : Activity() {
    internal val service by lazy { (application as Client).service }
    internal val settings by lazy { Preferences(service.prefs) }
    internal val posters = Posters()
    internal val pairing = Pairing(this)
    private val signIn = SignIn(this)
    private val io = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())
    private val timeline = Shelf()
    private val channels = Shelf(authors = true)
    private val broadcasts = Shelf(liveOnly=true)
    private var incompleteBroadcasts = false
    private var checkedChannels=0
    private var liveFailures=0
    private val liveKey = Runnable {
        if(active && shelf===broadcasts && panel==null && media==null) loadBroadcasts()
    }
    private var origin = timeline
    internal var shelf = timeline
        private set
    internal var user:Profile? = null
        private set
    private var media: PlayerScreen? = null
    private data class Layer(val panel:Panel,val index:Int,val y:Int)
    private var playerOrigin: Layer? = null
    private val parents = mutableListOf<Layer>()
    internal var panel: Panel? = null
        private set
    private lateinit var frame: FrameLayout
    private lateinit var list: FeedView
    private var selection: Future<*>? = null
    private var openingKey: String? = null
    private var playRequested = false
    private var ticket = 0L
    private var session = 0L
    private var initialized = false
    private var active = false
    private var pendingDownload:Download?=null
    private var pendingLink:Intent?=null
    private val refreshScheduled = Runnable {
        if (active && panel == null && media==null && shelf.live?.meta?.scheduled==true) fetchLive(shelf)
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setPalette(settings.dark)
        window.decorView.setBackgroundColor(INK)
        frame = FrameLayout(this)
        list = FeedView(this, posters, {open(it)}, ::switch, ::refresh, ::next, ::toolbar)
        frame.addView(list, FrameLayout.LayoutParams(-1,-1))
        setContentView(frame)
        list.requestFocus()
        if (intent.action==Intent.ACTION_VIEW) pendingLink=intent
        start()
    }

    override fun onNewIntent(intent:Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_VIEW) {
            if (initialized) pairing.open(intent) else pendingLink=intent
        }
    }

    @Suppress("DEPRECATION")
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        if (hasFocus) media?.restoreFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // A delayed focus request from the previous page must never control playback.
        if (media?.handleRemote(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() {
        super.onResume()
        active = true
        media?.foreground()
        resumeLivePoll()
        scheduleLive()
    }
    override fun onPause() {
        active = false
        main.removeCallbacks(refreshScheduled)
        main.removeCallbacks(liveKey)
        stopLivePoll()
        media?.background()
        super.onPause()
    }
    override fun onStop() {
        media?.stopDecoding()
        super.onStop()
    }
    override fun onDestroy() {
        stopLivePoll()
        session++
        cancelOpen()
        pairing.stop()
        signIn.stop()
        media?.close()
        media = null
        panel?.onClose?.invoke()
        parents.forEach { it.panel.onClose?.invoke() }
        io.shutdownNow()
        main.removeCallbacksAndMessages(null)
        list.pauseImages()
        posters.release()
        super.onDestroy()
    }

    override fun dump(prefix:String, fd:FileDescriptor?, writer:PrintWriter, args:Array<out String>?) {
        if (args?.contains("session-status")==true) {
            writer.println(service.health())
            writer.println(posters.stats())
            writer.println("TV_LIVE checked=$checkedChannels errors=$liveFailures online=${broadcasts.items.count{!it.meta.scheduled}} scheduled=${broadcasts.items.count{it.meta.scheduled}}")
            media?.let {writer.println(it.health())}
            val surface=when {
                media!=null -> "player"
                panel!=null -> "detail"
                shelf.channel!=null -> "blog"
                shelf.authors -> "subscriptions"
                shelf.liveOnly -> "live"
                else -> "feed"
            }
            writer.println("TV_VIEW page=$surface items=${shelf.items.size} selected=${shelf.selected} first=${shelf.first} busy=${shelf.loading}")
            return
        }
        super.dump(prefix,fd,writer,args)
    }

    internal fun <T> request(work: () -> T, authAware:Boolean=true, complete: (Result<T>) -> Unit): Future<*> {
        val expected = session
        return io.submit {
            val result = try { Result.success(work()) }
                catch (e: Exception) { Result.failure(e) }
            if (!Thread.currentThread().isInterrupted) main.post {
                if (session == expected && !isDestroyed && !isFinishing) {
                    if (authAware && result.exceptionOrNull() is LoginRequired) loginNeeded()
                    else complete(result)
                }
            }
        }
    }

    private fun start() {
        session++
        shelf = timeline
        initialized = false
        timeline.message = ""
        timeline.loading = true
        timeline.filter=Filter(oldest=settings.oldest)
        list.show(timeline)
        request({
            if (!service.hasSession()) throw LoginRequired()
            service.profile()
        }) { result ->
            timeline.loading = false
            result.fold({
                initialized = true
                user=it
                load(timeline, false)
                pendingLink?.let(pairing::open)
                pendingLink=null
            }, {
                timeline.message = message(it)
                list.show(timeline)
            })
        }
    }

    private fun reset() {
        session++
        initialized=false
        user=null
        incompleteBroadcasts = false
        pendingDownload=null
        closePlayer()
        cancelOpen()
        dismissAll()
        posters.clear()
        list.pauseImages()
        pairing.stop()
        AudioService.current?.stopAudio()
        for (s in listOf(timeline,channels,broadcasts,shelf).distinct()) {
            s.pending?.cancel(true)
            s.pending=null
            s.revision++
            s.accept(Page("",emptyList()),false)
            s.filter=Filter()
            s.loaded=false
            s.loading=false
            s.live=null
        }
        shelf=timeline
        origin=timeline
        list.show(shelf)
    }

    internal fun restartSession() { reset(); start() }

    internal fun loginNeeded() {
        reset()
        val p=Panel(this,"Вход в Boosty", "Выбери способ входа. Сохранённый аккаунт используется автоматически.")
        p.choice("Войти по QR с другого устройства",pairing::receive)
        p.choice("По номеру телефона",signIn::phone)
        p.choice("Через сайт Boosty",signIn::web)
        p.choice("Проверить сохранённую сессию") { dismissPanel();start() }
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK))
            p.choice("Вставить данные своей сессии",signIn::ownSession)
        p.choice("Открыть видео с устройства", ::chooseFile)
        p.choice("Закрыть приложение", ::finish)
        showPanel(p)
    }

    private fun toolbar(id:Int) {
        if (!initialized) {if(!timeline.loading) start();return}
        list.leaveBar()
        when(id) {
            0 -> search()
            1 -> if (shelf.authors || shelf.liveOnly) search() else filters(shelf.filter)
            2 -> refresh()
            3 -> actionsMenu()
            4 -> open(shelf.current, true)
        }
    }

    internal fun switch(section: Int) {
        if (!initialized) return
        cancelOpen()
        if (shelf.channel != null) shelf.pending?.cancel(true)
        main.removeCallbacks(liveKey)
        val previous=shelf
        shelf=when(section) {
            0 -> timeline
            1 -> channels
            2 -> broadcasts
            else -> if (previous.channel!=null) origin else timeline
        }
        list.leaveBar()
        list.show(shelf)
        if (shelf===broadcasts) {
            if (previous!==broadcasts || !broadcasts.loaded) loadBroadcasts()
        } else if (!shelf.loaded) load(shelf,false) else next()
    }

    // Only look for broadcasts while the viewer has explicitly opened the live tab.
    // Two concurrent reads at most. A partial failure is different from no live shows.
    private fun loadBroadcasts() {
        if (broadcasts.loading || shelf!==broadcasts || !initialized) return
        main.removeCallbacks(liveKey)
        val revision=++broadcasts.revision
        incompleteBroadcasts = false
        broadcasts.loading=true
        broadcasts.message="Проверяем каналы…"
        list.show(broadcasts)
        val cached=channels.items.takeIf {channels.loaded && channels.filter.search.isBlank()}
        broadcasts.pending=request({cached ?: service.channels()}) { answer ->
            if (revision!=broadcasts.revision) return@request
            val blogs=answer.getOrNull()?.filter {it.blog.isNotBlank()}?.distinctBy{it.blog}
            if (blogs==null) {
                broadcasts.loading=false
                broadcasts.message="Не удалось получить список подписок"
                if (shelf===broadcasts) {
                    list.show(broadcasts)
                    scheduleLive()
                }
                return@request
            }
            val waiting=java.util.ArrayDeque(blogs)
            val found=mutableListOf<Card>()
            val term=broadcasts.filter.search
            checkedChannels=0
            liveFailures=0
            var running=0
            fun pump() {
                if (revision!=broadcasts.revision) return
                if (shelf !== broadcasts || !active || panel != null || media != null) {
                    broadcasts.revision++
                    incompleteBroadcasts = true
                    broadcasts.loading=false
                    return
                }
                while(running<2 && waiting.isNotEmpty()) {
                    val channel=waiting.removeFirst()
                    running++
                    request({service.live(channel.blog)}) { reply ->
                        if (revision!=broadcasts.revision) return@request
                        running--
                        checkedChannels++
                        if (reply.isFailure && reply.exceptionOrNull() !is Gone) liveFailures++
                        reply.getOrNull()?.let {
                            val card = it.copy(author=channel.heading)
                            if (card.heading.contains(term,true) || card.author.contains(term,true)) {
                                found.add(card)
                                // Make the first match selectable while slower channels are still pending.
                                if (found.size == 1 && broadcasts.items.isEmpty() &&
                                    shelf === broadcasts && active && panel == null && media == null) {
                                    broadcasts.accept(Page("",listOf(card)),false)
                                    list.show(broadcasts)
                                }
                            }
                        }
                        pump()
                    }
                }
                if (running==0) {
                    val visible=found.sortedWith(compareBy<Card>{it.meta.scheduled}.thenByDescending {it.created})
                    broadcasts.loading=false
                    broadcasts.accept(Page("",visible),false)
                    broadcasts.message=when {
                        liveFailures>0 -> "Не удалось проверить каналов: $liveFailures. Обновить — через меню"
                        visible.isEmpty() && term.isNotEmpty() -> "Эфиры по запросу не найдены"
                        visible.isEmpty() -> "Сейчас никто из подписок не в эфире"
                        else -> ""
                    }
                    list.show(broadcasts)
                    scheduleLive()
                }
            }
            pump()
        }
    }

    internal fun refresh() {
        cancelOpen()
        if (!initialized) { if (!timeline.loading) start(); return }
        if (shelf.loading) return
        load(shelf, false)
        if(shelf===timeline && !channels.loading) load(channels,false)
    }

    internal fun applyFilter(value:Filter) {
        dismissAll()
        cancelOpen()
        if (shelf===timeline) settings.oldest=value.oldest
        shelf.pending?.cancel(true)
        shelf.loading=false
        shelf.filter=value
        shelf.live=null
        shelf.accept(Page("",emptyList()),false)
        load(shelf,false)
    }

    private fun next() {
        if (shelf.next.isNotBlank() && shelf.selected>=shelf.items.size-3) load(shelf, true)
    }

    private fun load(target:Shelf,append:Boolean) {
        if (target.liveOnly) {loadBroadcasts();return}
        if (target.loading) return
        val channel = target.channel
        val cursor = if (append) target.next else ""
        val revision=++target.revision
        val query=target.filter
        val me=user
        target.loading=true
        target.message=""
        if(shelf===target) list.show(target)
        if(channel!=null && !append && query.search.isBlank()) fetchLive(target)
        target.pending=request({
            if(target.authors) {
                val all = service.channels().toMutableList()
                if(me!=null && me.blog.isNotBlank() && all.none { it.blog==me.blog }) {
                    val myBlog=try {service.library.blog(me.blog)} catch (e:LoginRequired) {throw e}
                        catch (_:java.io.IOException) { null }
                    if (myBlog!=null) all.add(0,myBlog)
                }
                Page("",all.filter { it.heading.contains(query.search,true) || it.author.contains(query.search,true) })
            } else service.library.page(channel?.blog,query,cursor)
        }) { result ->
            if(target.revision!=revision) return@request
            target.loading=false
            target.pending=null
            result.fold({ page ->
                val items=if(channel==null) page.cards else page.cards.map {
                    it.copy(blog=it.blog.ifBlank{channel.blog},author=it.author.ifBlank{channel.heading})
                }
                val visible=if(!append && target.live!=null) listOfNotNull(target.live)+items else items
                target.accept(Page(page.next,visible),append)
            }, {
                target.message=message(it)
            })
            if(shelf===target) list.show(target)
            if (result.isSuccess && target===timeline && !append && !channels.loaded && !channels.loading) {
                list.postOnAnimation {
                    if (active && initialized && shelf === timeline && media == null && !channels.loaded) load(channels,false)
                }
            }
        }
    }

    private fun scheduleLive() {
        main.removeCallbacks(refreshScheduled)
        main.removeCallbacks(liveKey)
        if (active && initialized && shelf===broadcasts && panel==null && media==null)
            main.postDelayed(liveKey, if (incompleteBroadcasts) 0 else 60_000)
        if (active && shelf.live?.meta?.scheduled==true && panel==null && media==null)
            main.postDelayed(refreshScheduled,30_000)
    }

    private fun fetchLive(target:Shelf) {
        val author=target.channel ?: return
        val revision=target.revision
        request({service.live(author.blog)}) { result ->
            if (shelf!==target || target.revision!=revision) return@request
            if (result.isSuccess || result.exceptionOrNull() is Gone) {
                val old=target.live
                val card=result.getOrNull()?.copy(author=author.heading)
                target.live=card
                val items = listOfNotNull(card)+target.items.filterNot { it.key==old?.key || it.key==card?.key }
                val selected=target.current?.key
                target.items=items
                target.selected=items.indexOfFirst{it.key==selected}.coerceAtLeast(0)
                target.moveToSelection()
                list.show(target)
            }
            scheduleLive()
        }
    }

    internal fun syncLiveCard(blog: String, updated: Card?) {
        for (target in listOf(shelf, broadcasts).distinct()) {
            val oldLive = target.live
            val matchesLive = oldLive?.blog == blog
            val matchesItem = target.items.any { it.kind == Kind.LIVE && it.blog == blog }
            if (!matchesLive && !matchesItem) continue
            val selectedKey = target.current?.key
            if (updated == null) {
                if (matchesLive) target.live = null
                target.items = target.items.filterNot { it.kind == Kind.LIVE && it.blog == blog }
            } else {
                val merged = updated.copy(author = updated.author.ifBlank {
                    oldLive?.author ?: target.items.firstOrNull { it.kind == Kind.LIVE && it.blog == blog }?.author.orEmpty()
                })
                if (matchesLive || target.channel?.blog == blog) target.live = merged
                var replaced = false
                target.items = target.items.map {
                    if (it.kind == Kind.LIVE && it.blog == blog && !replaced) { replaced = true; merged }
                    else it
                }
                if (!replaced && target.channel?.blog == blog) target.items = listOf(merged) + target.items
            }
            target.selected = target.items.indexOfFirst { it.key == selectedKey }.coerceAtLeast(0)
            target.moveToSelection()
        }
        list.show(shelf)
    }

    // A manual refresh supersedes the timer, including already queued callbacks.
    private var pollJob: Future<*>? = null
    private var pollTick: Runnable? = null
    private fun stopLivePoll() {
        pollTick?.let { main.removeCallbacks(it) }
        pollTick = null
        pollJob?.cancel(true)
        pollJob = null
    }

    private fun resumeLivePoll() {
        val page = panel ?: return
        if (active && media == null) page.scheduledLive?.let { pollScheduledLive(it, page) }
    }

    internal fun pollScheduledLive(card: Card, page: Panel, immediate: Boolean = false) {
        if (panel !== page) return
        stopLivePoll()
        page.scheduledLive = card.takeIf { it.meta.scheduled }
        var manual = immediate
        lateinit var tick: Runnable
        tick = Runnable {
            if (pollTick !== tick || !active || panel !== page || media != null || isDestroyed || isFinishing) return@Runnable
            pollJob = request({ service.liveState(card.blog) }) { result ->
                if (pollTick !== tick || !active || panel !== page || media != null) return@request
                pollJob = null
                val error = result.exceptionOrNull()
                if (result.isSuccess) {
                    val state = result.getOrNull()
                    if (state == null) {
                        syncLiveCard(card.blog, null)
                        page.scheduledLive = null
                        toast("Эфир завершён или отменён")
                        return@request
                    }
                    val (latestRaw, detail) = state
                    val latest = latestRaw.copy(author = card.author.ifBlank { latestRaw.author })
                    syncLiveCard(card.blog, latest)
                    if (!latest.meta.scheduled && latest.access == Access.OPEN && detail.videos.isNotEmpty()) {
                        showDetail(latest, detail, replace = true)
                        return@request
                    }
                    if (manual) {
                        showDetail(latest, detail, replace = true)
                        if (latest.meta.scheduled) toast("Эфир ещё не начался")
                        return@request
                    }
                } else if (error is Gone) {
                    syncLiveCard(card.blog, null)
                    page.scheduledLive = null
                    toast("Эфир завершён или отменён")
                    return@request
                } else if (manual) {
                    toast(message(error!!))
                }
                manual = false
                if (page.scheduledLive != null) main.postDelayed(tick, 15_000L)
            }
        }
        pollTick = tick
        main.postDelayed(tick, if (immediate) 0L else 15_000L)
    }

    internal fun updateLike(card:Card):Card {
        val add = !card.meta.liked
        val updated=card.copy(meta=card.meta.copy(liked=add,
            likes=(card.meta.likes+if(add)1L else -1L).coerceAtLeast(0)))
        if (shelf.live?.key==card.key) shelf.live=updated
        shelf.items=shelf.items.map { if (it.key==card.key) updated else it }
        list.show(shelf)
        return updated
    }

    private fun cancelOpen() {
        ticket++
        if(selection!=null) shelf.message=""
        selection?.cancel(true)
        openingKey = null
        selection=null
    }

    internal fun channel(card:Card) {
        if(card.blog.isBlank()) {toast("У автора нет доступной страницы");return}
        dismissAll()
        cancelOpen()
        if (shelf.channel==null) origin=shelf
        shelf=Shelf(card.copy(id=card.blog,kind=Kind.CHANNEL,poster="",
            title=if(card.kind==Kind.CHANNEL) card.heading else card.author.ifBlank{card.blog}))
        shelf.filter=Filter(oldest=settings.oldest)
        load(shelf,false)
    }

    internal fun openSelected() = open(shelf.current)

    private fun open(card:Card?, direct:Boolean=false) {
        if (card == null) {refresh();return}
        if (selection != null) {
            if (openingKey == card.key) {
                playRequested = direct
                return
            }
            cancelOpen()
        }
        if (card.kind == Kind.CHANNEL) {channel(card);return}
        if (card.blog.isBlank()) {showProblem("У публикации нет адреса канала.") {refresh()};return}
        openingKey = card.key
        playRequested = direct
        val current = ++ticket
        shelf.message = "Открываем публикацию…"
        list.show(shelf)
        if (card.kind == Kind.LIVE) {
            selection = request({ service.liveState(card.blog) ?: throw Gone() }, false) { result ->
                if (current != ticket) return@request
                val requested = playRequested
                selection=null
                shelf.message=""
                list.show(shelf)
                if (!active || panel!=null || shelf.current?.key!=card.key) return@request
                if (result.exceptionOrNull() is LoginRequired) { loginNeeded(); return@request }
                result.fold({ (latestRaw, detail) ->
                    val latest = latestRaw.copy(author = card.author.ifBlank { latestRaw.author })
                    syncLiveCard(card.blog, latest)
                    if (detail.access!=Access.OPEN && card.access==Access.OPEN) removePoster(card)
                    val first=detail.videos.firstOrNull()
                    if (first!=null && requested) play(latest,first)
                    else showDetail(latest,detail)
                }, { e ->
                    if (e is Gone) syncLiveCard(card.blog, null)
                    if (e is NoAccess || e is Gone) removePoster(card)
                    showProblem(message(e)) {open(card,requested)}
                })
            }
            return
        }
        selection = request({ service.detail(card) }, false) { result ->
            if (current != ticket) return@request
            val requested = playRequested
            selection=null
            shelf.message=""
            list.show(shelf)
            if (!active || panel!=null || shelf.current?.key!=card.key) return@request
            if (result.exceptionOrNull() is LoginRequired) { loginNeeded(); return@request }
            result.fold({ detail ->
                if(detail.access!=Access.OPEN && card.access==Access.OPEN) removePoster(card)
                val effective=card.copy(access=detail.access)
                val first=detail.videos.firstOrNull()
                if (first!=null && requested) play(effective,first)
                else showDetail(effective,detail)
            }, { e ->
                if (e is NoAccess || e is Gone) removePoster(card)
                showProblem(message(e)) {open(card,requested)}
            })
        }
    }

    private fun removePoster(card: Card) {
        list.pauseImages()
        posters.clear()
        for (page in listOf(timeline,shelf).distinct()) {
            page.items=page.items.map { item ->
                if(item.key==card.key) item.copy(access=Access.LOCKED,poster="") else item
            }
        }
        list.show(shelf)
    }

    internal fun showPanel(p:Panel) {
        stopLivePoll()
        list.visibility=View.INVISIBLE
        panel?.let {
            parents.add(Layer(it,it.index(),it.scrollY))
            frame.removeView(it)
        }
        panel=p
        if (media!=null) p.visibility=View.INVISIBLE
        frame.addView(p,FrameLayout.LayoutParams(-1,-1))
        p.post {if(panel===p && media==null) p.focusStart()}
    }

    internal fun dismissPanel() {
        stopLivePoll()
        panel?.let {it.onClose?.invoke();frame.removeView(it)}
        val resume=parents.removeLastOrNull()
        panel=resume?.panel
        if(resume==null) {
            if (media==null) {
                list.visibility=View.VISIBLE
                list.requestFocus()
            }
            scheduleLive()
        } else {
            if (media!=null) resume.panel.visibility=View.INVISIBLE
            frame.addView(resume.panel,FrameLayout.LayoutParams(-1,-1))
            resume.panel.resume(resume.index,resume.y)
            resumeLivePoll()
        }
    }
    internal fun dismissAll() {
        parents.forEach { it.panel.onClose?.invoke() }
        parents.clear()
        dismissPanel()
        list.leaveBar()
    }
    internal fun replacePanel(p:Panel, preserve:Boolean=false) {
        val index=panel?.index() ?: -1
        val y=panel?.scrollY ?: 0
        panel?.let { it.onClose?.invoke();frame.removeView(it) }
        panel=null
        showPanel(p)
        if(preserve) p.resume(index,y)
    }
    internal fun showProblem(text:String,retry:()->Unit) {
        val p=Panel(this,"Не удалось открыть",text)
        p.choice("Повторить") {dismissPanel();retry()}
        p.choice("Назад",::dismissPanel)
        showPanel(p)
    }

    internal fun play(card:Card, video:Video, forceInternal:Boolean=false, showChat:Boolean=false,
                      chatApi: ChatApi? = null) {
        if(media!=null || !active) return
        if (settings.external && !forceInternal && video.id.isNotBlank()) {
            externalPlayer(card,video)
            return
        }
        AudioService.current?.pause()
        val player=PlayerScreen(
            this, card, video, service, ::closePlayer,
            refresh = { callback ->
                request({
                    val detail = if (card.kind == Kind.LIVE)
                        service.liveState(card.blog)?.second ?: throw Gone()
                    else service.detail(card)
                    refreshedVideo(card,video,detail)
                }) { callback(it.getOrNull()) }
            },
            chatApi = chatApi,
            external = if (video.id.isNotBlank()) { current -> closePlayer(); externalPlayer(card, current) } else null
        )
        playerOrigin=panel?.let { Layer(it,it.index(),it.scrollY) }
        stopLivePoll()
        media=player
        panel?.visibility=View.INVISIBLE
        list.visibility=View.INVISIBLE
        frame.addView(player,FrameLayout.LayoutParams(-1,-1))
        player.restoreFocus()
        player.begin(showChat)
    }
    private fun closePlayer() {
        val player = media ?: return
        media=null
        player.close()
        frame.removeView(player)
        val origin=playerOrigin
        playerOrigin=null
        val page=panel
        if (page==null) {
            list.visibility=View.VISIBLE
            list.requestFocus()
        } else {
            page.visibility=View.VISIBLE
            page.refreshPositions()
            if (origin!=null && origin.panel===page) page.resume(origin.index,origin.y)
            else page.focusStart()
        }
        resumeLivePoll()
        scheduleLive()
    }

    internal fun changePalette() {
        settings.dark=!settings.dark
        setPalette(settings.dark)
        window.decorView.setBackgroundColor(INK)
        list.palette()
        dismissAll()
        settingsPanel()
    }

    internal fun download(file:Download) {
        val needStorage=Build.VERSION.SDK_INT<29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)!=PackageManager.PERMISSION_GRANTED
        val notify=Build.VERSION.SDK_INT>=33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED
        if(needStorage || notify) {
            pendingDownload=file
            requestPermissions(arrayOf(if(needStorage) Manifest.permission.WRITE_EXTERNAL_STORAGE
                else Manifest.permission.POST_NOTIFICATIONS),85)
        } else file.start(this)
    }
    override fun onRequestPermissionsResult(requestCode:Int,permissions:Array<out String>,results:IntArray) {
        super.onRequestPermissionsResult(requestCode,permissions,results)
        if (requestCode!=85) return
        val file=pendingDownload?:return
        pendingDownload=null
        if(Build.VERSION.SDK_INT>=29 || results.firstOrNull()==PackageManager.PERMISSION_GRANTED) file.start(this)
        else toast("Нужен доступ к папке загрузок")
    }

    @Suppress("DEPRECATION")
    internal fun chooseFile() {
        try {
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("video/*"),71)
        } catch (_: ActivityNotFoundException) {
            toast("На устройстве нет приложения для выбора файла.")
        }
    }
    @Deprecated("Activity API")
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        val uri=data?.data ?: return
        if(requestCode!=71 || resultCode!=RESULT_OK || uri.scheme!="content") return
        val card=Card("local","Видео на устройстве","","","",0,Access.OPEN,Kind.VIDEO,0)
        main.post { play(card,Video("",card.title,0,false,listOf(Source("direct",uri.toString())))) }
    }

    @Deprecated("Activity API")
    override fun onBackPressed() {
        when {
            media != null -> if (media?.back()!=true) closePlayer()
            panel!=null && !initialized && parents.isEmpty() -> finish()
            panel!=null -> dismissPanel()
            selection!=null -> {cancelOpen();list.show(shelf)}
            list.leaveBar() -> Unit
            shelf.channel!=null || shelf.authors || shelf.liveOnly -> switch(-1)
            else -> finish()
        }
    }

    internal fun message(e:Throwable) = when (e) {
        is NoAccess -> "Автор ограничил доступ к материалу"
        is Gone -> "Публикация недоступна или эфир закончился"
        else -> "Не удалось загрузить данные. Проверь соединение."
    }
}
