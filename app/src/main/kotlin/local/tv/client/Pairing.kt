package local.tv.client

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.util.Base64
import android.view.WindowManager
import android.widget.ImageView
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.io.*
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Collections
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.math.min

internal fun MainActivity.qr(title:String,value:String,explanation:String="",closed:()->Unit={}):AlertDialog? {
    val dim=min(resources.displayMetrics.heightPixels,resources.displayMetrics.widthPixels)
    val side=(dim*.48f).toInt().coerceIn(230,720)
    val matrix=try {
        QRCodeWriter().encode(value,BarcodeFormat.QR_CODE,side,side,
            mapOf(EncodeHintType.CHARACTER_SET to "UTF-8", EncodeHintType.MARGIN to 4))
    } catch (_: Exception) {
        toast("Ссылка слишком длинная для QR")
        closed()
        return null
    }
    val pixels=IntArray(matrix.width*matrix.height) {
        if(matrix[it%matrix.width,it/matrix.width]) Color.BLACK else Color.WHITE
    }
    val image = ImageView(this).apply {
        setImageBitmap(Bitmap.createBitmap(pixels,matrix.width,matrix.height,Bitmap.Config.RGB_565))
        adjustViewBounds=true
        maxHeight=side
        contentDescription=title
    }
    val dialog=AlertDialog.Builder(this).setTitle(title).setView(image)
        .setNegativeButton("Закрыть",null).apply {
            if(explanation.isNotBlank()) setMessage(explanation)
        }.create()
    dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    dialog.setOnDismissListener { closed() }
    dialog.show()
    return dialog
}

private const val SCHEME = "airboostylogin"
private const val CODEC = Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING
private const val TIMEOUT = 120_000

private fun pairKeys():KeyPair = KeyPairGenerator.getInstance("EC").apply {
    initialize(ECGenParameterSpec("secp256r1"))
}.generateKeyPair()

private fun addresses():List<Inet4Address> =
    Collections.list(NetworkInterface.getNetworkInterfaces()).filter { it.isUp && !it.isLoopback }
        .flatMap { Collections.list(it.inetAddresses) }.filterIsInstance<Inet4Address>()
        .filter {it.isSiteLocalAddress}

// Only numeric private addresses are accepted. No credential is ever included in the QR or URI.
internal class Invite(val host:String,val port:Int,val publicKey:ByteArray) {
    fun link():String = Uri.Builder().scheme(SCHEME).authority("pair")
        .appendQueryParameter("host",host)
        .appendQueryParameter("port",port.toString())
        .appendQueryParameter("key",Base64.encodeToString(publicKey,CODEC))
        .build().toString()
    companion object {
        fun from(uri:Uri):Invite? = runCatching {
            require(uri.scheme==SCHEME && uri.host=="pair" && uri.toString().length<512)
            val host=requireNotNull(uri.getQueryParameter("host"))
            require(host.split('.').let {parts -> parts.size==4 && parts.all {
                it.toIntOrNull()?.let { n -> n in 0..255 && n.toString()==it } == true
            }})
            val address=InetAddress.getByName(host)
            require(address is Inet4Address && address.isSiteLocalAddress)
            val port=requireNotNull(uri.getQueryParameter("port")).toInt()
            require(port in 1024..65535)
            val pub=Base64.decode(uri.getQueryParameter("key"),CODEC)
            require(pub.size in 80..120)
            Invite(host, port, pub)
        }.getOrNull()
    }
}

// Short-lived in-memory channel. Both parties must check the same number before sending.
// The two directions and the confirmation prompt use different keys.
internal class PairChannel(local: KeyPair, peer:ByteArray, server:Boolean) {
    private val secret:ByteArray
    private val context:ByteArray
    init {
        val other=KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(peer))
        secret=KeyAgreement.getInstance("ECDH").run {
            init(local.private);doPhase(other,true);generateSecret()
        }
        val own=local.public.encoded
        context=if(server) own+peer else peer+own
    }
    private fun key(label:String)=MessageDigest.getInstance("SHA-256").run {
        update("tv-pair-v1:$label".toByteArray());update(context);digest(secret)
    }
    fun matchCode():String {
        val n=java.nio.ByteBuffer.wrap(key("display")).int ushr 1
        return String.format(Locale.US,"%06d",n%1_000_000)
    }
    fun send(out:DataOutputStream,label:String,write:(DataOutputStream)->Unit) {
        val bytes=ByteArrayOutputStream()
        DataOutputStream(bytes).use(write)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,SecretKeySpec(key(label),"AES"))
        val encrypted=cipher.doFinal(bytes.toByteArray())
        check(cipher.iv.size==12)
        out.writeInt(encrypted.size);out.write(cipher.iv);out.write(encrypted);out.flush()
    }
    fun receive(input:DataInputStream,label:String):DataInputStream {
        val count=input.readInt()
        require(count in 16..24_576)
        val nonce=ByteArray(12).also(input::readFully)
        val encrypted=ByteArray(count).also(input::readFully)
        val cipher=Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,SecretKeySpec(key(label),"AES"),GCMParameterSpec(128,nonce))
        return DataInputStream(cipher.doFinal(encrypted).inputStream())
    }
    fun forget(){secret.fill(0)}
}

internal class Pairing(private val host: MainActivity) {
    private var job:Job?=null
    private var prompt:AlertDialog?=null
    private var code:AlertDialog?=null

    private class Job {
        @Volatile var server:ServerSocket?=null
        @Volatile var peer:Socket?=null
        @Volatile var cancelled=false
        var ready=false
        val latch=CountDownLatch(1)
        fun stop() {
            cancelled=true
            latch.countDown()
            runCatching {server?.close()}
            runCatching {peer?.close()}
        }
    }
    fun stop() {
        val last=job
        job=null
        last?.stop()
        code?.dismiss();code=null
        prompt?.dismiss();prompt=null
    }

    private fun confirm(j:Job, channel:PairChannel, sending:Boolean) {
        host.runOnUiThread {
            if(job!==j || j.cancelled) return@runOnUiThread
            // Do not cancel the accepted channel when its QR is replaced.
            code?.setOnDismissListener(null)
            code?.dismiss()
            code=null
            prompt=AlertDialog.Builder(host)
                .setTitle("Код сверки  ${channel.matchCode()}")
                .setMessage(if(sending)
                    "Передать доступ к аккаунту? Соглашайся, только если код совпадает на твоём телевизоре."
                    else "Проверь, что на втором устройстве показан тот же код.")
                .setNegativeButton("Отмена") {_,_->stop()}
                .setPositiveButton(if(sending)"Передать вход" else "Принять") {_,_->j.ready=true;j.latch.countDown()}
                .setOnCancelListener {stop()}.create().also {
                    it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    it.show()
                }
        }
        check(j.latch.await(90,TimeUnit.SECONDS) && j.ready && !j.cancelled)
    }

    private fun start(operation:(Job)->Boolean) {
        stop()
        val current=Job()
        job=current
        host.request({try { operation(current) } finally { current.stop() }},false) { result ->
            if(job!==current) return@request
            stop()
            result.fold({ received ->
                if(received) host.restartSession() else host.toast("Вход передан")
            },{host.toast("Не удалось связать устройства. Проверь Wi-Fi и открой новый QR.")})
        }
    }

    fun receive() = start { j ->
        val local=addresses().firstOrNull() ?: throw IOException()
        val keys=pairKeys()
        ServerSocket(0,1,local).use { server ->
            j.server=server
            server.soTimeout=TIMEOUT
            if(j.cancelled) throw IOException()
            val invite=Invite(local.hostAddress!!,server.localPort,keys.public.encoded)
            host.runOnUiThread {
                if(job===j) code=host.qr("Вход по QR", invite.link(),
                    "Открой камеру на телефоне с этим клиентом и той же сетью Wi-Fi. QR действует две минуты.") { stop() }
            }
            server.accept().use { socket ->
                j.peer=socket
                socket.soTimeout=TIMEOUT
                require(socket.inetAddress.isSiteLocalAddress && !j.cancelled)
                val input=DataInputStream(socket.getInputStream())
                val output=DataOutputStream(socket.getOutputStream())
                val count=input.readUnsignedShort()
                require(count in 80..120)
                val channel=PairChannel(keys,ByteArray(count).also(input::readFully),true)
                try {
                    confirm(j,channel,false)
                    channel.send(output,"accept"){it.writeBoolean(true)}
                    val session=channel.receive(input,"session").use {
                        Session(it.readUTF(),it.readUTF(),it.readLong(),it.readUTF())
                    }
                    check(!j.cancelled)
                    host.service.verifyAndAdopt(session)
                    runCatching {channel.send(output,"done"){it.writeBoolean(true)}}
                } finally {channel.forget()}
            }
        }
        true
    }

    fun open(intent:Intent):Boolean {
        val uri=intent.data ?: return false
        if(intent.action!=Intent.ACTION_VIEW || uri.scheme!=SCHEME) return false
        intent.data=null
        val invite=Invite.from(uri)
        if(invite==null) {host.toast("Недействительный QR");return true}
        if(!host.service.hasSession()){host.toast("Сначала войди на телефоне, затем повтори сканирование");return true}
        AlertDialog.Builder(host).setTitle("Подключить свой телевизор?")
            .setMessage("Сначала сверь код. Доступ будет передан только после твоего подтверждения.")
            .setNegativeButton("Отмена",null)
            .setPositiveButton("Сверить код") {_,_-> send(invite)}.show()
        return true
    }

    private fun send(invite:Invite) = start { j ->
        val keys=pairKeys()
        val channel=PairChannel(keys,invite.publicKey,false)
        try {
            Socket().use { socket ->
                j.peer=socket
                socket.soTimeout=TIMEOUT
                socket.connect(InetSocketAddress(invite.host,invite.port),7000)
                val input=DataInputStream(socket.getInputStream())
                val output=DataOutputStream(socket.getOutputStream())
                val publicKey=keys.public.encoded
                output.writeShort(publicKey.size);output.write(publicKey);output.flush()
                confirm(j,channel,true)
                check(channel.receive(input,"accept").readBoolean() && !j.cancelled)
                val current=host.service.sessionForPairing()
                channel.send(output,"session") {
                    it.writeUTF(current.access);it.writeUTF(current.refresh)
                    it.writeLong(current.expiresAt);it.writeUTF(current.device)
                }
                check(channel.receive(input,"done").readBoolean())
            }
        } finally { channel.forget() }
        false
    }
}
