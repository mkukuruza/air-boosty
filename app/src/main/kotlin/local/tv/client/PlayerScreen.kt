package local.tv.client

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.GestureDetector
import android.view.ScaleGestureDetector
import android.widget.SeekBar
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import kotlin.math.roundToInt

internal class PlayerScreen(
    context: Context,
    private val card: Card,
    private var video: Video,
    private val service: Service,
    private val exit: () -> Unit,
    private val refresh: ((Video?) -> Unit) -> Unit,
    private val external: ((Video) -> Unit)? = null,
    private val chatApi: ChatApi? = null
) : FrameLayout(context), Player.Listener {
    private val surface = SurfaceView(context)
    private val engine = ExoPlayer.Builder(context)
        .setAudioAttributes(AudioAttributes.DEFAULT, true)
        .setHandleAudioBecomingNoisy(true)
        .build()
    private val autoSelection = engine.trackSelectionParameters
    private val limit = deviceLimit(video.live,Build.PRODUCT)
    private var variants = streams(video,limit)
    private val preferences = Preferences(service.prefs)
    private var chosen = prefer(variants,minOf(limit,preferences.quality))
    private var sizing = preferences.scale
    private var zoom = 1f
    private var offsetX = 0f
    private var offsetY = 0f
    private var scrub = false
    private var pinching = false
    private val hud = Hud(context)
    private val settingsButton = Button(context).apply {
        text="↑   Настройки"
        isAllCaps=false
        textSize=17f
        setTextColor(INK)
        val inset=context.dp(20)
        setPadding(inset,0,inset,0)
        background=GradientDrawable().apply {
            cornerRadius=context.dp(10).toFloat()
            setColor(WARM)
        }
        setOnClickListener { settings() }
        // On a remote Up opens this directly. OK always belongs to the video.
        isFocusable=false
    }
    private var chat: ChatPanel? = null
    private var wantChat = false
    private var menuDraft = ""
    private val canChat get() = engine.playbackState != Player.STATE_ENDED && video.live && video.chat != null && card.access == Access.OPEN &&
        card.kind == Kind.LIVE && !card.meta.scheduled && card.blog.isNotBlank()

    private fun syncChat() {
        val target = video.chat
        if (closed || failed || !wantChat || !foreground || menu != null || !canChat || target == null) {
            val keepDraft = menu != null && !closed && foreground && wantChat && !failed && canChat
            if (!keepDraft) menuDraft = ""
            chat?.let {
                if (keepDraft) menuDraft = it.unsentText
                it.stop()
                removeView(it)
            }
            chat = null
        } else if (chat == null) {
            val panel = ChatPanel(context, target, chatApi ?: BoostyChat(service,card.blog,target), menuDraft) {
                setChat(false)
            }
            menuDraft = ""
            chat = panel
            addView(panel, LayoutParams(chatWidth(), -1, Gravity.END))
            panel.start()
        }
        settingsButton.translationX = if (chat != null) -chatWidth().toFloat() else 0f
        hud.invalidate()
    }

    private fun chatWidth(): Int {
        val w = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        return maxOf((w * .34f).toInt(), context.dp(272)).coerceAtMost(w / 2)
    }

    private fun setChat(show: Boolean) {
        wantChat = show && canChat
        syncChat()
        requestFocus()
        show("")
        scheduleHide()
    }

    private var menu: Panel? = null
    private var parentMenu: Panel? = null
    private var parentIndex = -1
    private var speed = playbackSpeed(video.live, service.speed)
    private var preferredHeight = preferences.quality
    private val tracksByHeight = mutableMapOf<Int, TrackSelectionOverride>()
    private var selectedHeight = Int.MAX_VALUE
    private var lastGood = service.resume(video)
    private val checkpoint = service.track(video)
    private var recovering = false
    private val retries = RetryGate()
    private var closed = false
    private var foreground = true
    private var heardHeartbeat = false
    private var nextHeartbeat = 0L
    private var resumeAfterPause = false
    private var needsPrepare = false
    private var positionValid = false
    private var failed = false
    private var aspect = 0f
    private val hide = Runnable {
        if (!closed && engine.isPlaying && menu == null) controls(false)
    }
    private val buffer = Runnable {
        if (!closed && engine.playbackState == Player.STATE_BUFFERING) show("Буферизация…")
    }
    private val tick = object : Runnable {
        override fun run() {
            if (closed || !engine.isPlaying || !foreground) return
            if (!video.live) capture(false)
            if (hud.visibility == VISIBLE) hud.invalidate()
            if (!video.live || hud.visibility == VISIBLE) postDelayed(this, 1000)
        }
    }
    private val heartbeat = object : Runnable {
        override fun run() {
            if (closed || !video.live || !foreground || !engine.isPlaying) return
            heardHeartbeat = true
            service.heartbeat(card.blog,false)
            nextHeartbeat = android.os.SystemClock.elapsedRealtime() + 30_000
            postDelayed(this,30_000)
        }
    }

    init {
        setBackgroundColor(Color.BLACK)
        isFocusable = true
        isFocusableInTouchMode = true
        if (Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false)
        addView(surface, LayoutParams(-1,-1,Gravity.CENTER))
        addView(hud,LayoutParams(-1,-1))
        addView(settingsButton, LayoutParams(-2,context.dp(50),Gravity.TOP or Gravity.END).apply {
            marginEnd=context.dp(36)
            topMargin=context.dp(24)
        })
        engine.setVideoSurfaceView(surface)
        engine.addListener(this)
        engine.setPlaybackSpeed(speed)
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    fun health():String {
        val state=when(engine.playbackState) {
            Player.STATE_READY -> "ready"
            Player.STATE_BUFFERING -> "buffering"
            Player.STATE_ENDED -> "ended"
            else -> "idle"
        }
        val counters=engine.videoDecoderCounters
        val audio=engine.audioFormat
        val failure = engine.playerError
        // Expose codes and exception types only. Messages can contain signed media URLs.
        val error = if (failure == null) "" else generateSequence<Throwable>(failure) { it.cause }
            .take(6).joinToString(",", prefix=" error=${failure.errorCode}/") { it.javaClass.simpleName }
        return "TV_PLAY type=${if(video.live) "live" else "recording"} state=$state playing=${engine.isPlaying} "+
            "height=${engine.videoSize.height} frames=${counters?.renderedOutputBufferCount ?: 0} "+
            "width=${engine.videoSize.width} fps=${engine.videoFormat?.frameRate ?: 0f} dropped=${counters?.droppedBufferCount ?: 0} "+
            "audioHz=${audio?.sampleRate ?: 0} channels=${audio?.channelCount ?: 0} "+
            "menu=${menu!=null} hud=${hud.isShown} focus=${hasFocus()} " +
            "chat=${chat!=null} rows=${chat?.count ?: 0} chatFocus=${chat?.hasFocus()==true}$error"
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun trackLabel():String {
        val height=engine.videoSize.height
        if (height<=0) return ""
        val fps=engine.videoFormat?.frameRate ?: 0f
        return "${height}p"+if (fps>0 && fps.isFinite()) "   ·   ${fps.roundToInt()} кадр/с" else ""
    }

    fun restoreFocus() {
        if (closed) return
        val page=menu
        if (page==null) { if (chat?.hasFocus() != true) requestFocus() }
        else if (!page.hasFocus()) page.focusStart()
    }

    fun begin(showChat: Boolean = false) {
        if (chosen == null) errorPanel() else {
            load(lastGood,true)
            if (showChat && canChat) setChat(true)
        }
    }

    private fun applyQuality() {
        val params = autoSelection.buildUpon()
        if (preferredHeight != Int.MAX_VALUE && chosen?.format != Format.FILE) {
            // Start at the requested resolution even before the manifest's tracks are reported.
            params.clearViewportSizeConstraints().setForceHighestSupportedBitrate(true)
                .setMaxVideoSize(if (limit == 1080) 1920 else Int.MAX_VALUE, minOf(preferredHeight, limit))
        } else if (limit != Int.MAX_VALUE) {
            params.setMaxVideoSize(1920, limit)
        }
        // A saved preference can be missing on a different video.
        selectedHeight = if (preferredHeight == Int.MAX_VALUE) Int.MAX_VALUE else
            tracksByHeight.keys.filter { it <= preferredHeight }.maxOrNull()
                ?: tracksByHeight.keys.minOrNull() ?: Int.MAX_VALUE
        tracksByHeight[selectedHeight]?.let { params.setOverrideForType(it) }
        val next = params.build()
        if (engine.trackSelectionParameters != next) engine.trackSelectionParameters = next
    }

    private fun load(ms: Long, play: Boolean) {
        val stream = chosen ?: return errorPanel()
        tracksByHeight.clear()
        applyQuality()
        positionValid = false
        failed = false
        show("Загрузка…")
        val spec = MediaItem.Builder().setUri(stream.source.url)
        when(stream.format) {
            Format.HLS -> spec.setMimeType(MimeTypes.APPLICATION_M3U8)
            Format.DASH -> spec.setMimeType(MimeTypes.APPLICATION_MPD)
            Format.FILE -> Unit
        }
        // Changes within one adaptive manifest never come through this path.
        engine.setMediaItem(spec.build(),if (video.live) C.TIME_UNSET else ms.coerceAtLeast(0))
        if (!foreground) {
            resumeAfterPause = play
            needsPrepare = true
            return
        }
        needsPrepare = false
        engine.playWhenReady = play
        engine.prepare()
    }

    private fun capture(flush: Boolean) {
        if (video.live || closed || !positionValid) return
        lastGood = if (engine.playbackState==Player.STATE_ENDED) 0L
            else engine.contentPosition.coerceAtLeast(0L)
        service.save(checkpoint,lastGood,flush)
    }

    override fun onPlaybackStateChanged(state: Int) {
        if (closed) return
        removeCallbacks(buffer)
        when (state) {
            Player.STATE_READY -> {
                positionValid = true
                retries.onReady()
                show("")
                if (engine.isPlaying) scheduleHide()
            }
            Player.STATE_IDLE -> Unit
            Player.STATE_BUFFERING -> postDelayed(buffer,500)
            Player.STATE_ENDED -> {
                capture(true)
                stopHeartbeat()
                if (video.live) { wantChat = false; syncChat() }
                show(if (video.live) "Эфир завершён" else "Конец записи   ·   OK  Сначала")
            }
        }
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (closed) return
        keepScreenOn = isPlaying
        removeCallbacks(tick)
        if (isPlaying) {
            show("")
            scheduleHide()
            if (video.live) {
                removeCallbacks(heartbeat)
                postDelayed(heartbeat, (nextHeartbeat - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0))
            }
        } else {
            if (!engine.playWhenReady) {
                capture(true)
                stopHeartbeat()
                if (!failed) show("Пауза")
            }
        }
    }

    override fun onTracksChanged(tracks: Tracks) {
        if (closed || tracks.isEmpty || chosen?.format == Format.FILE) return
        tracksByHeight.clear()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (index in 0 until group.length) {
                val height = group.getTrackFormat(index).height
                if (height in 1..limit && group.isTrackSupported(index) && height !in tracksByHeight) {
                    tracksByHeight[height] = TrackSelectionOverride(group.mediaTrackGroup, index)
                }
            }
        }
        applyQuality()
    }
    override fun onVideoSizeChanged(size:VideoSize) {
        if (size.width<=0 || size.height<=0) return
        aspect = size.width*size.pixelWidthHeightRatio/size.height
        fitVideo()
        hud.invalidate()
    }
    override fun onSizeChanged(w:Int,h:Int,oldw:Int,oldh:Int) {
        fitVideo()
        chat?.let {
            it.layoutParams = it.layoutParams.apply { width = chatWidth() }
            settingsButton.translationX = -chatWidth().toFloat()
        }
    }
    private fun fitVideo() {
        if (width<=0 || height<=0 || aspect<=0) return
        val (w,h)=videoFrame(width,height,aspect,sizing,zoom)
        val lp=surface.layoutParams
        if (lp.width!=w || lp.height!=h) {lp.width=w;lp.height=h;surface.layoutParams=lp}
        val dx=(w-width).coerceAtLeast(0)/2f
        val dy=(h-height).coerceAtLeast(0)/2f
        offsetX=offsetX.coerceIn(-dx,dx)
        offsetY=offsetY.coerceIn(-dy,dy)
        surface.translationX=offsetX
        surface.translationY=offsetY
    }

    override fun onPlayerError(error: PlaybackException) {
        if (closed || recovering) return
        capture(true)
        positionValid=false
        stopHeartbeat()
        if (video.id.isBlank() || !retries.tryAutoRetry()) errorPanel()
        else retry(auto = true)
    }

    private fun retry(auto: Boolean = false) {
        if (!auto) retries.markManualRetry()
        dismissMenu()
        if (video.id.isBlank()) { load(lastGood,true);return }
        if (recovering || closed) return
        recovering = true
        show("Обновляем ссылку…")
        val play = engine.playWhenReady || resumeAfterPause || failed
        refresh { updated ->
            if (closed) return@refresh
            recovering=false
            if (updated==null) {errorPanel();return@refresh}
            chat?.let { it.stop(); removeView(it) }
            chat = null
            if (video.chat?.streamId != updated.chat?.streamId) wantChat = false
            video=updated
            variants=streams(video,limit)
            chosen=variants.firstOrNull { it.format==chosen?.format && it.height==chosen?.height } ?: variants.firstOrNull()
            load(lastGood,play)
            syncChat()
        }
    }

    private fun stopHeartbeat() {
        removeCallbacks(heartbeat)
        nextHeartbeat = 0L
        if (heardHeartbeat) {heardHeartbeat=false;service.heartbeat(card.blog,true)}
    }

    private fun controls(visible:Boolean) {
        val state=if (visible && menu==null) VISIBLE else INVISIBLE
        hud.visibility=state
        settingsButton.visibility=state
    }

    private fun show(message:String) {
        removeCallbacks(hide)
        hud.note=message
        controls(true)
        hud.invalidate()
        if (engine.isPlaying) {removeCallbacks(tick);postDelayed(tick,1000)}
    }

    private fun scheduleHide() {
        removeCallbacks(hide)
        if (engine.isPlaying && menu==null) postDelayed(hide,5000)
    }

    private fun errorPanel() {
        if (closed) return
        failed=true
        show("")
        displayMenu(Panel(context,"Видео недоступно","Проверь подключение или открой публикацию ещё раз.").apply {
            choice("Повторить",::retry)
            if (external != null && video.id.isNotBlank()) choice(videoPlayerLabel(true, video)) { external.invoke(video) }
            choice("Вернуться к списку",exit)
        })
    }

    private fun displayMenu(value: Panel, nested:Boolean=false) {
        removeCallbacks(hide)
        if (nested) {
            parentMenu=menu
            parentIndex=menu?.index() ?: -1
        } else parentMenu=null
        menu?.let { removeView(it) }
        menu = value
        syncChat()
        controls(false)
        val screen=width.takeIf { it>0 } ?: resources.displayMetrics.widthPixels
        addView(value, LayoutParams((screen*.45f).toInt().coerceIn(minOf(context.dp(360),screen),screen), -1, Gravity.END))
        value.focusStart()
        value.post { if (value===menu && !closed) restoreFocus() }
    }

    private fun dismissMenu() {
        menu?.let { removeView(it) }
        menu=null
        parentMenu=null
        syncChat()
        restoreFocus()
        show(if (engine.playWhenReady) "" else "Пауза")
        scheduleHide()
    }

    private fun changeSpeed(rate: Float) {
        if (video.live) return
        speed=rate.coerceIn(.5f,3f)
        service.speed=speed
        engine.setPlaybackSpeed(speed)
        dismissMenu()
        show("${speed}×")
        scheduleHide()
    }

    private fun setScale(mode:Scale) {
        sizing=mode
        preferences.scale=mode
        zoom=1f;offsetX=0f;offsetY=0f
        fitVideo()
        dismissMenu()
        show(mode.label)
        scheduleHide()
    }

    private fun switchStream(next: Stream) {
        capture(false)
        chosen = next
        load(lastGood, engine.playWhenReady)
    }

    private fun settings() {
        if (failed || recovering) return
        val now=trackLabel()
        val p=Panel(context,"Воспроизведение",if (now.isBlank()) "" else "Сейчас   ·   $now")
        if (canChat) {
            p.choice(if (wantChat) "Скрыть чат" else "Показать чат") {
                wantChat = !wantChat
                dismissMenu()
            }
        } else if (video.live) p.label("Чат этого эфира недоступен", 15f)
        val automatic = variants.filter { it.format != Format.FILE }
        val filesByHeight = variants.filter { it.format == Format.FILE }.associateBy { it.height }
        val current = chosen?.takeIf { it.format == Format.FILE }?.height ?: selectedHeight
        val heights = (tracksByHeight.keys + filesByHeight.keys).sortedDescending()
        if (automatic.isNotEmpty() || heights.size > 1) {
            val label = if (current == 0) "Исходный файл" else qualityLabel(current)
            p.choice("Качество   ·   $label") {
                val quality = Panel(context, "Качество")
                fun option(height: Int, name: String) {
                    val button = quality.choice((if (height == current) "✓  " else "") + name) {
                        dismissMenu()
                        if (height != 0) {
                            preferredHeight = height
                            if (!video.live) preferences.quality = height
                        }
                        val next = when {
                            height == Int.MAX_VALUE -> chosen?.takeIf { it.format != Format.FILE } ?: automatic.first()
                            height in tracksByHeight -> chosen
                            else -> filesByHeight[height]
                        }
                        if (next != null && next !== chosen) {
                            switchStream(next)
                        } else if (height != current) {
                            applyQuality()
                            // Discard segments buffered at the previous resolution, retaining position and pause.
                            if (height != Int.MAX_VALUE && engine.videoSize.height != height) {
                                engine.stop()
                                engine.prepare()
                            }
                        }
                        show(name)
                        scheduleHide()
                    }
                    if (height == current) quality.initialFocus(button)
                }
                if (automatic.isNotEmpty()) option(Int.MAX_VALUE, "Авто")
                for (height in heights) option(height, filesByHeight[height]?.label() ?: qualityLabel(height))
                displayMenu(quality,true)
            }
        }
        if (automatic.size > 1) {
            automatic.forEachIndexed { index, stream ->
                if (stream !== chosen && (index > 0 || chosen?.format != Format.FILE)) {
                    p.choice(sourceLabel(index)) {
                        dismissMenu()
                        switchStream(stream)
                    }
                }
            }
        }
        if (!video.live) p.choice("Скорость  ·  ${speed}×") {
            val rates=Panel(context,"Скорость записи")
            val label=rates.label("${speed}×")
            val slider=SeekBar(context).apply {
                max=50
                progress=((speed-0.5f)*20+0.5f).toInt().coerceIn(0,50)
            }
            slider.setOnSeekBarChangeListener(object:SeekBar.OnSeekBarChangeListener{
                override fun onProgressChanged(v:SeekBar,value:Int,user:Boolean){ label.text="${(value+10)/20f}×" }
                override fun onStartTrackingTouch(v:SeekBar){}
                override fun onStopTrackingTouch(v:SeekBar){ changeSpeed((v.progress+10)/20f) }
            })
            rates.add(slider)
            rates.choice("Применить"){changeSpeed((slider.progress+10)/20f)}
            SPEEDS.forEach { rate -> rates.choice((if (speed==rate) "✓  " else "")+"${rate}×") {changeSpeed(rate)} }
            displayMenu(rates,true)
        }
        p.choice("Масштаб   ·   ${sizing.label}") {
            val modes=Panel(context,"Масштаб")
            Scale.entries.forEach{value ->
                modes.choice((if(value==sizing)"✓  " else "")+value.label){setScale(value)}
            }
            displayMenu(modes,true)
        }
        val files=downloadable(video)
        if (files.isNotEmpty() && context is MainActivity) {
            p.choice("Скачать запись") {
                val downloads=Panel(context,"Выбери файл")
                files.forEach { source ->
                    downloads.choice(source.label()){
                        (context as MainActivity).videoDownload(video,source)
                        dismissMenu()
                    }
                }
                displayMenu(downloads,true)
            }
        }
        if (external != null && video.id.isNotBlank()) {
            p.choice(videoPlayerLabel(true, video)) { external.invoke(video) }
        }
        p.choice("Закрыть меню",::dismissMenu)
        displayMenu(p)
    }

    private fun toggle() {
        if (recovering || closed) return
        if (engine.playbackState==Player.STATE_ENDED) {
            if (video.live) return
            engine.seekTo(0L)
            engine.play()
        } else if (engine.playWhenReady) engine.pause() else {
            if (video.live) engine.seekToDefaultPosition()
            engine.play()
        }
    }

    private fun jump(dir: Int, repeats: Int, tap:Boolean=false) {
        if (video.live || recovering || !positionValid) return
        val by = when {
            tap -> 10_000L
            repeats>=15 -> 60_000L
            repeats>=5 -> 15_000L
            else -> 5_000L
        }
        val to = (engine.currentPosition + dir*by)
            .coerceIn(0L,engine.duration.takeIf { it>0 } ?: Long.MAX_VALUE)
        engine.seekTo(to)
        show(if (engine.playWhenReady) "" else "Пауза")
        scheduleHide()
    }

    fun handleRemote(event:KeyEvent):Boolean {
        if (closed) return false
        val focused = chat?.hasFocus() == true
        if (canChat && menu == null && !failed) {
            val code = event.keyCode
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT || code == KeyEvent.KEYCODE_PROG_RED ||
                (chat != null && code == KeyEvent.KEYCODE_DPAD_LEFT)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    when {
                        code == KeyEvent.KEYCODE_PROG_RED -> setChat(!wantChat)
                        code == KeyEvent.KEYCODE_DPAD_LEFT -> if (focused) requestFocus() else setChat(false)
                        chat == null -> setChat(true)
                        focused -> chat?.toLatest()
                        else -> chat?.focusChat()
                    }
                }
                return true
            }
        }
        when (playerKey(event.keyCode,event.action,event.repeatCount,menu!=null || focused)) {
            null -> return false
            PlayerKey.Consumed -> Unit
            PlayerKey.Toggle -> if (!failed) toggle()
            PlayerKey.Play -> if (!failed && (!engine.playWhenReady || engine.playbackState==Player.STATE_ENDED)) toggle()
            PlayerKey.Pause -> engine.pause()
            PlayerKey.Forward -> jump(1,event.repeatCount)
            PlayerKey.Rewind -> jump(-1,event.repeatCount)
            PlayerKey.Settings -> if (menu==null) settings() else if (!failed) dismissMenu()
            PlayerKey.Controls -> {
                show(if (engine.playWhenReady) "" else "Пауза")
                scheduleHide()
            }
            PlayerKey.Stop -> exit()
        }
        return true
    }
    private val pinch by lazy {
        ScaleGestureDetector(context,object:ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d:ScaleGestureDetector):Boolean {
                zoom=(zoom*d.scaleFactor).coerceIn(1f,5f)
                if(zoom<1.04f) zoom=1f
                fitVideo()
                show("${(zoom*100).toInt()} %")
                scheduleHide()
                return true
            }
        }).apply { isQuickScaleEnabled=false }
    }
    private val gestures by lazy {
        GestureDetector(context,object:GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e:MotionEvent)=true
            override fun onDoubleTap(e:MotionEvent):Boolean {
                if (!closed && !video.live) jump(if (e.x>width/2) 1 else -1,0,true)
                return true
            }
            override fun onSingleTapConfirmed(e:MotionEvent):Boolean {
                if (!closed && !pinching && !scrub) performClick()
                return true
            }
            override fun onScroll(start:MotionEvent?,e:MotionEvent,dx:Float,dy:Float):Boolean {
                if(zoom<=1f || pinching || scrub) return false
                offsetX-=dx;offsetY-=dy
                fitVideo()
                return true
            }
        })
    }
    override fun onTouchEvent(event:MotionEvent):Boolean {
        if (closed) return false
        if (menu!=null) {
            if(event.actionMasked==MotionEvent.ACTION_UP) if(failed) exit() else dismissMenu()
            return true
        }
        if(event.actionMasked==MotionEvent.ACTION_DOWN) {
            pinching=false
            scrub=!video.live && hud.visibility==VISIBLE && event.y>height*.855f && engine.duration>0
        }
        if(event.pointerCount>1) {pinching=true;scrub=false}
        pinch.onTouchEvent(event)
        if (scrub) {
            if (event.actionMasked==MotionEvent.ACTION_UP) {
                val progress=((event.x/width-.036f)/.928f).coerceIn(0f,1f)
                engine.seekTo((progress*engine.duration).toLong())
                show("");scheduleHide()
            }
        } else if(!pinching) gestures.onTouchEvent(event)
        return true
    }
    override fun performClick(): Boolean {super.performClick();toggle();return true}
    fun back():Boolean {
        if (chat != null) { setChat(false); return true }
        if (menu==null && zoom>1f) {setScale(sizing);return true}
        if (menu == null || failed) return false
        val parent=parentMenu
        if (parent==null) dismissMenu()
        else {
            val y=parent.scrollY
            displayMenu(parent)
            parent.resume(parentIndex,y)
        }
        return true
    }
    fun background() {
        if (closed || !foreground) return
        foreground=false
        syncChat()
        resumeAfterPause=engine.playWhenReady && engine.playbackState != Player.STATE_ENDED
        capture(true)
        engine.pause()
        stopHeartbeat()
    }
    // Release the decoder on Home, while retaining the media item and position.
    fun stopDecoding() {
        if (closed || foreground || needsPrepare) return
        removeCallbacks(buffer)
        removeCallbacks(tick)
        removeCallbacks(hide)
        needsPrepare = !failed && !recovering && engine.currentMediaItem != null
        positionValid = false
        engine.stop()
    }
    fun foreground() {
        if (foreground || closed) return
        foreground=true
        syncChat()
        if (!failed && !recovering) {
            if (video.live && (needsPrepare || resumeAfterPause)) engine.seekToDefaultPosition()
            if (needsPrepare) {
                needsPrepare = false
                engine.prepare()
            }
            if (resumeAfterPause) engine.play()
        }
        resumeAfterPause=false
    }
    fun close() {
        if (closed) return
        capture(true)
        closed=true
        syncChat()
        removeCallbacks(tick)
        removeCallbacks(buffer)
        removeCallbacks(hide)
        stopHeartbeat()
        engine.removeListener(this)
        engine.clearVideoSurfaceView(surface)
        engine.release()
    }

    private inner class Hud(context: Context):View(context) {
        var note = ""
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(c: Canvas) {
            if (closed) return
            val scale = minOf(width/1280f,height/720f)
            val x=46*scale
            val top=height-145*scale
            val title=textInk(24*scale,Color.WHITE,true)
            val info=textInk(17*scale,0xffd6dce5.toInt())
            paint.color=0xe0101419.toInt()
            c.drawRect(0f,top,width.toFloat(),height.toFloat(),paint)
            val track=trackLabel()
            val visibleWidth = width - (chat?.width ?: 0)
            val right=visibleWidth-x-info.measureText(track)
            c.drawText(video.title.ifBlank{card.heading}.fit(title,right-x-24*scale),x,top+40*scale,title)
            c.drawText(track,right,top+40*scale,info)
            if (video.live) {
                val elapsed=if (card.created>0) "    "+clock(System.currentTimeMillis()/1000-card.created) else ""
                c.drawText("●  ПРЯМОЙ ЭФИР"+elapsed,x,top+81*scale,textInk(16*scale,0xffff8958.toInt(),true))
            } else {
                val duration=engine.duration.coerceAtLeast(0)
                val at=engine.currentPosition.coerceAtLeast(0)
                paint.color=RULE
                c.drawRect(x,top+65*scale,width-x,top+70*scale,paint)
                if (duration>0) {
                    paint.color=WARM
                    c.drawRect(x,top+65*scale,x+(width-2*x)*(at.toFloat()/duration).coerceIn(0f,1f),top+70*scale,paint)
                }
                c.drawText(clock(at/1000)+"   /   "+clock(duration/1000)+"    ·    ${speed}×",x,top+108*scale,info)
            }
            val tip=when {
                note.isNotBlank() && note!="Пауза" -> note
                !engine.playWhenReady -> "Пауза       OK   Продолжить"
                chat?.hasFocus() == true -> "→   Вниз      ←   К видео"
                chat != null -> "→   К чату      ←   Скрыть"
                canChat -> "OK   Пауза      ↑   Настройки      →   Чат"
                video.live -> "OK   Пауза       ↑   Настройки"
                else -> "OK   Пауза       ←  →   5 с       ↑   Настройки"
            }
            c.drawText(tip,visibleWidth-x-info.measureText(tip),top+108*scale,info)
        }
    }
}
