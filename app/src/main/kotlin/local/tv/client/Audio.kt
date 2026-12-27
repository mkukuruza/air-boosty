package local.tv.client

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.IBinder
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

// Holds no Activity. Playback can continue while reading another post or the display sleeps.
class AudioService : android.app.Service(), Player.Listener {
    private val id=411
    private lateinit var engine: ExoPlayer
    private lateinit var session: MediaSession
    private var title=""
    private var foreground=false
    private var active=false

    override fun onCreate() {
        super.onCreate()
        engine=ExoPlayer.Builder(this)
            .setAudioAttributes(AudioAttributes.Builder().setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .setUsage(C.USAGE_MEDIA).build(),true)
            .setHandleAudioBecomingNoisy(true).setWakeMode(C.WAKE_MODE_LOCAL).build()
        engine.addListener(this)
        session=MediaSession(this,"audio").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { engine.play() }
                override fun onPause() { engine.pause() }
                override fun onStop() { stopAudio() }
                override fun onSeekTo(pos:Long) { engine.seekTo(pos.coerceAtLeast(0)) }
                override fun onFastForward() { jump(10_000) }
                override fun onRewind() { jump(-10_000) }
            })
        }
        current=this
    }

    override fun onBind(intent:Intent?):IBinder?=null
    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        val uri=intent?.getStringExtra("media")
        when {
            intent?.action=="stop" -> stopAudio()
            intent?.action=="toggle" && active -> toggle()
            uri!=null && uri.startsWith("https://") -> {
                title=intent.getStringExtra("title")?.ifBlank { "Аудиозапись" } ?: "Аудиозапись"
                active=true
                session.isActive=true
                session.setMetadata(android.media.MediaMetadata.Builder()
                    .putString(android.media.MediaMetadata.METADATA_KEY_TITLE,title).build())
                showNotification()
                engine.setMediaItem(MediaItem.fromUri(uri))
                engine.prepare()
                engine.play()
            }
            !active -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun showNotification() {
        val launch=PendingIntent.getActivity(this,0,Intent(this,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val pause=if(engine.playWhenReady)"Пауза" else "Играть"
        val note=requestBuilder(this,"playback","Проигрыватель")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title).setContentIntent(launch).setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this,
                if(engine.playWhenReady)android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play),
                pause,actionIntent(this,AudioService::class.java,"toggle",id)).build())
            .addAction(Notification.Action.Builder(android.graphics.drawable.Icon.createWithResource(this,
                android.R.drawable.ic_menu_close_clear_cancel),"Стоп",actionIntent(this,AudioService::class.java,"stop",id)).build())
            .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken)
                .setShowActionsInCompactView(0,1)).build()
        if(!foreground) {startForeground(id,note);foreground=true}
        else getSystemService(NotificationManager::class.java).notify(id,note)
    }

    override fun onEvents(player:Player,events:Player.Events) {
        if (!active) return
        if (engine.playbackState==Player.STATE_ENDED) { stopAudio();return }
        if (engine.playerError!=null) return
        val state=when {
            engine.isPlaying -> PlaybackState.STATE_PLAYING
            engine.playbackState==Player.STATE_BUFFERING -> PlaybackState.STATE_BUFFERING
            else -> PlaybackState.STATE_PAUSED
        }
        val actions=PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_STOP or PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_FAST_FORWARD or PlaybackState.ACTION_REWIND
        session.setPlaybackState(PlaybackState.Builder().setActions(actions)
            .setState(state,engine.currentPosition,if(engine.isPlaying) 1f else 0f).build())
        if(events.contains(Player.EVENT_PLAY_WHEN_READY_CHANGED)) showNotification()
    }
    override fun onPlayerError(error:PlaybackException) {
        toast("Не удалось воспроизвести аудио")
        stopAudio()
    }
    fun toggle() {
        if (engine.playWhenReady) engine.pause() else engine.play()
    }
    fun pause() { engine.pause() }
    fun jump(by:Long) {
        engine.seekTo((engine.currentPosition+by).coerceIn(0,engine.duration.takeIf { it>0L } ?: Long.MAX_VALUE))
    }
    fun summary():String = buildString {
        append(title)
        append("\n")
        append(if (engine.playWhenReady) "Воспроизведение" else "Пауза")
        append("   ").append(clock(engine.currentPosition/1000))
        if(engine.duration>0) append(" / ").append(clock(engine.duration/1000))
    }
    fun stopAudio() {
        active=false
        session.isActive=false
        engine.stop()
        stopForeground(STOP_FOREGROUND_REMOVE)
        foreground=false
        stopSelf()
    }
    override fun onDestroy() {
        if (current===this) current=null
        engine.removeListener(this)
        engine.release()
        session.release()
        super.onDestroy()
    }
    companion object {
        internal var current:AudioService?=null
            private set
    }
}

internal fun MainActivity.openAudio(file:FilePart) {
    if(!file.url.startsWith("https://")) {toast("Запись недоступна");return}
    val intent=Intent(this,AudioService::class.java).putExtra("media",file.url).putExtra("title",file.title)
    try {
        if(Build.VERSION.SDK_INT>=26) startForegroundService(intent) else startService(intent)
        audioPanel()
    } catch (_:Exception) { toast("Не удалось запустить проигрыватель") }
}

internal fun MainActivity.audioPanel() {
    val panel = Panel(this,"Аудио","")
    val status = panel.label("Подготовка записи…")
    panel.choice("Воспроизведение / пауза"){AudioService.current?.toggle()}
    panel.choice("Назад на 10 секунд"){AudioService.current?.jump(-10_000)}
    panel.choice("Вперёд на 10 секунд"){AudioService.current?.jump(10_000)}
    panel.choice("Остановить"){AudioService.current?.stopAudio();dismissPanel()}
    panel.choice("Продолжить чтение",::dismissPanel)
    showPanel(panel)
    val tick=object: Runnable {
        var initial=true
        override fun run() {
            if(!panel.isAttachedToWindow) return
            val audio=AudioService.current
            if (audio!=null) status.text=audio.summary()
            else if (!initial) status.text="Воспроизведение завершено"
            initial=false
            if (audio!=null || status.text=="Подготовка записи…") panel.postDelayed(this,1000)
        }
    }
    panel.post(tick)
}
