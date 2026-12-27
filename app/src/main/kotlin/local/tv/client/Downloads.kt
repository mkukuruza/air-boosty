package local.tv.client

import android.app.*
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.IOException
import java.io.OutputStream
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

internal fun fileType(raw: String):String {
    val ext=raw.lowercase().substringAfterLast('.')
    return ext.takeIf { it.matches(Regex("[a-z0-9]{1,9}")) }.orEmpty()
}

internal fun fileName(title:String, suffix:String):String {
    val name=title.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"),"_")
        .trim(' ','.').ifBlank { "Материал" }
    val ext=fileType(suffix)
    val end=if(ext.isEmpty()) "" else ".$ext"
    val base=if(end.isNotEmpty() && name.endsWith(end,true)) name.dropLast(end.length) else name
    return base.take(52).trimEnd { it.isHighSurrogate() }+end
}

internal class Download(val url: String, title:String, extension:String) {
    val name=fileName(title,extension)
    val mime=MimeTypeMap.getSingleton().getMimeTypeFromExtension(fileType(name)) ?: "application/octet-stream"
    fun start(host:MainActivity) {
        if(!url.startsWith("https://") || url.substringBefore('?').lowercase().let {
                it.endsWith(".mpd") || it.endsWith(".m3u8")
            }) { host.toast("Для скачивания нужен отдельный файл");return }
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                host.startForegroundService(Intent(host, DownloadService::class.java)
                    .putExtra("name",name).putExtra("url",url).putExtra("mime",mime))
            } else {
                val dm=host.getSystemService(DownloadManager::class.java)
                dm.enqueue(DownloadManager.Request(Uri.parse(url)).setTitle(name).setMimeType(mime)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS,name)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED))
            }
            host.toast("Скачивание началось")
        } catch (_: Exception) { host.toast("Не удалось запустить скачивание") }
    }
}

internal fun requestBuilder(context:Context,id:String,title:String):Notification.Builder {
    if(Build.VERSION.SDK_INT<26) {
        @Suppress("DEPRECATION")
        return Notification.Builder(context)
    }
    context.getSystemService(NotificationManager::class.java)
        .createNotificationChannel(NotificationChannel(id,title,NotificationManager.IMPORTANCE_LOW))
    return Notification.Builder(context,id)
}

internal fun actionIntent(context:Context, service:Class<*>, action:String, id:Int) =
    PendingIntent.getService(context, id,Intent(context,service).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

internal data class ByteSlice(val first:Long,val last:Long,val size:Long)
internal fun parseRange(value:String?, expected:Long, total:Long):ByteSlice {
    val fields=Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(value.orEmpty())
        ?.groupValues ?: throw IOException("Missing byte range")
    val n=fields.drop(1).map { it.toLongOrNull() ?: throw IOException("Bad byte range") }
    val span=ByteSlice(n[0],n[1],n[2])
    if (span.first!=expected || span.last<span.first || span.last>=span.size ||
        total>=0 && span.size!=total) throw IOException("Inconsistent byte range")
    return span
}

// Write only complete files. Signed links stay in memory for the duration of this transfer.
class DownloadService : android.app.Service() {
    private val io=Executors.newSingleThreadExecutor()
    private val cancelled=AtomicBoolean()
    @Volatile private var connection:HttpsURLConnection?=null
    private val id=410
    private var version=0
    private var active=false
    private var name=""
    private val notifications get()=getSystemService(NotificationManager::class.java)
    override fun onBind(intent:Intent?):IBinder?=null

    private fun notice(percent:Int): Notification {
        val action=actionIntent(this,DownloadService::class.java,"cancel",id)
        return requestBuilder(this,"media-transfer","Скачивание")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(name).setOnlyAlertOnce(true).setOngoing(true)
            .setProgress(100,percent.coerceAtLeast(0),percent<0)
            .addAction(Notification.Action.Builder(null,"Отменить",action).build()).build()
    }

    override fun onStartCommand(intent:Intent?,flags:Int,startId:Int):Int {
        version=startId
        if(intent?.action=="cancel") {
            cancelled.set(true)
            connection?.disconnect()
            if(!active) stopSelf()
            return START_NOT_STICKY
        }
        if(active) { toast("Уже скачивается файл. Дождись завершения.");return START_NOT_STICKY }
        val url=intent?.getStringExtra("url")
        if(Build.VERSION.SDK_INT<29 || url==null || !url.startsWith("https://")) {
            stopSelf();return START_NOT_STICKY
        }
        name=intent.getStringExtra("name").orEmpty()
        active=true
        cancelled.set(false)
        startForeground(id,notice(-1))
        val mime=intent.getStringExtra("mime")
        io.execute {
            val result=try {
                val values=ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME,name)
                    put(MediaStore.Downloads.MIME_TYPE,mime)
                    put(MediaStore.Downloads.IS_PENDING,1)
                }
                val target=contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,values)
                    ?: throw IOException()
                try {
                    contentResolver.openOutputStream(target,"w")?.use { transfer(url,it) } ?: throw IOException()
                    if (cancelled.get()) throw IOException()
                    values.clear();values.put(MediaStore.Downloads.IS_PENDING,0)
                    if(contentResolver.update(target,values,null,null)!=1) throw IOException()
                } catch(e:Exception) {
                    contentResolver.delete(target,null,null)
                    throw e
                }
                "Файл сохранён в загрузках"
            } catch (_:Exception) { if(cancelled.get()) "Загрузка отменена" else "Не удалось скачать файл" }
            android.os.Handler(mainLooper).post {
                active=false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(version)
                toast(result)
            }
        }
        return START_NOT_STICKY
    }

    private fun transfer(url:String,out:OutputStream) {
        var at=0L
        var total=-1L
        var lastNotification=0L
        val buffer=ByteArray(64*1024)
        var ranges=true
        while(!cancelled.get()) {
            val c=URL(url).openConnection() as HttpsURLConnection
            connection=c
            try {
                c.connectTimeout=10_000
                c.readTimeout=20_000
                c.setRequestProperty("Accept-Encoding","identity")
                if (ranges) c.setRequestProperty("Range","bytes=$at-${at+4L*1024*1024-1}")
                val end=when(c.responseCode) {
                    200 -> {
                        if (at>0) throw IOException()
                        total=c.contentLengthLong
                        total
                    }
                    206 -> parseRange(c.getHeaderField("Content-Range"),at,total).also {total=it.size}.last+1
                    416 -> if (at==0L && ranges) { ranges=false;continue } else throw IOException()
                    else -> throw IOException()
                }
                val before=at
                c.inputStream.use { input ->
                    while(!cancelled.get()) {
                        val n=input.read(buffer)
                        if(n<0) break
                        if(end>=0 && n>end-at) throw IOException()
                        out.write(buffer,0,n);at+=n
                        val now=android.os.SystemClock.elapsedRealtime()
                        if(now-lastNotification>800L) {
                            lastNotification=now
                            notifications.notify(id,notice(if(total>0)(at.toDouble()*100/total).toInt() else -1))
                        }
                    }
                }
                if (at==before || (end>=0 && at!=end)) throw IOException()
                if (total<0 || at==total) return
            } finally { c.disconnect();connection=null }
        }
        throw IOException()
    }
    override fun onDestroy() {
        cancelled.set(true)
        connection?.disconnect()
        io.shutdownNow()
        super.onDestroy()
    }
}
