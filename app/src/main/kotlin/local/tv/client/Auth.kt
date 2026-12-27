package local.tv.client

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.text.InputType
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import java.io.IOException
import java.net.URLDecoder
import java.util.UUID

// Keep secrets out of data-class toString, the activity state and the public intents.
internal class Session(
    val access: String, val refresh: String, val expiresAt: Long, val device: String
) {
    init {
        require(access.isNotBlank() && access.length<=8192 && refresh.length<=8192 && device.length<=256)
        require(access.all { it.code in 33..126 } && refresh.all { it.code in 33..126 })
        require(device.all { it.isLetterOrDigit() || it=='-' || it=='_' })
    }
}

internal fun webDeviceId(cookies: List<String>): String {
    val id = cookies.firstOrNull { it.startsWith("_clientId=") }?.substringAfter('=')
    return id?.takeIf { it.length in 1..256 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
        ?: UUID.randomUUID().toString()
}

internal fun phoneNumber(raw:String):String? {
    val digits=raw.filter { it in '0'..'9' }
    if (digits.length !in 10..15) return null
    return if(digits.length==10) "+7$digits" else "+$digits"
}

internal fun Context.toast(label: String) = Toast.makeText(this,label,Toast.LENGTH_SHORT).show()

internal fun MainActivity.inputDialog(
    heading: String, hint: String, initial: String = "",
    type:Int = InputType.TYPE_CLASS_TEXT, accept:String = "Готово", onAccept:(String)->Unit
) {
    val input = EditText(this).apply {
        inputType=type
        isSingleLine=true
        isSaveEnabled=false
        setHint(hint)
        setText(initial)
        setSelection(initial.length)
        if(android.os.Build.VERSION.SDK_INT>=26) importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
    }
    val dialog=AlertDialog.Builder(this).setTitle(heading).setView(input)
        .setNegativeButton("Отмена",null)
        .setPositiveButton(accept) {_,_->onAccept(input.text.toString().trim())}.create()
    dialog.setOnDismissListener { input.text.clear() }
    dialog.show()
    input.requestFocus()
}

internal class SignIn(private val host:MainActivity) {
    private var busy=false
    private var againAt = 0L
    private var challenge: Challenge? = null
    private var phone = ""
    private var web: WebView? = null
    private var browser: AlertDialog?=null
    private var serial=0

    fun stop() {
        serial++
        busy=false
        challenge=null
        phone=""
        browser?.dismiss()
    }

    fun phone() {
        if (busy) return
        host.inputDialog("Войти по номеру телефона","+7 …",phone,InputType.TYPE_CLASS_PHONE,"Запросить код") { raw ->
            val value=phoneNumber(raw)
            if (value==null) host.toast("Проверь номер, включая код страны")
            else {
                if(phone!=value) { challenge=null; againAt=0 }
                phone=value
                if (challenge!=null && android.os.SystemClock.elapsedRealtime()<againAt) code() else send(false)
            }
        }
    }

    private fun send(repeat:Boolean) {
        if (busy) return
        if (repeat && android.os.SystemClock.elapsedRealtime()<againAt) {
            host.toast("Повторный запрос доступен через минуту")
            return
        }
        busy=true
        val attempt=serial
        val number=phone
        host.request({ host.service.sendCode(number,repeat) }, false) { answer ->
            if (serial!=attempt) return@request
            busy=false
            answer.onSuccess {
                challenge=it
                againAt=android.os.SystemClock.elapsedRealtime()+60_000
                code()
            }.onFailure { host.toast("Не удалось отправить код. Проверь номер и подключение.") }
        }
    }

    private fun code() {
        val proof=challenge ?: return
        val input=EditText(host).apply {
            inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            isSingleLine=true
            hint="Код подтверждения"
            isSaveEnabled=false
        }
        val dialog=AlertDialog.Builder(host).setTitle("Подтверждение входа").setView(input)
            .setNegativeButton("Назад",null)
            .setNeutralButton("Запросить ещё") {_,_->send(true)}
            .setPositiveButton("Войти") {_,_->
                val pin=input.text.toString().trim()
                val number=phone
                if (pin.isEmpty()) host.toast("Введи код")
                else adopt { host.service.confirmCode(number,proof,pin) }
            }.create()
        dialog.setOnDismissListener {input.text.clear()}
        dialog.show()
    }

    private fun adopt(candidate:()->Session) {
        if (busy) return
        busy=true
        val attempt=serial
        host.request({
            val s=candidate()
            if (attempt!=serial) throw IOException()
            host.service.verifyAndAdopt(s)
        }, false) { result ->
            if(attempt!=serial) return@request
            busy=false
            result.fold({
                stop()
                host.restartSession()
            }, { host.toast("Boosty не подтвердил вход. Проверь данные или подключение.") })
        }
    }

    fun ownSession() {
        host.inputDialog("Войти с действующей сессией","Данные входа с твоего устройства",
            type=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD, accept="Войти") { value ->
            adopt {
                val raw=URLDecoder.decode(value.substringAfter("auth=",value).substringBefore(';'),"UTF-8")
                if (raw.matches(Regex("[a-fA-F0-9]{64}"))) Session(raw,"",0L,UUID.randomUUID().toString())
                else sessionFromWeb(raw)
            }
        }
    }

    private fun sessionFromWeb(raw:String, device:String = UUID.randomUUID().toString()):Session {
        val session=Bridge.webSession(raw.toByteArray())
        val expiry=if(session.expiry>10_000_000_000L) session.expiry/1000 else session.expiry
        return Session(session.access,session.refresh,expiry,device)
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun web() {
        if (web!=null) return
        val page=try { WebView(host) } catch (_: Exception) {
            host.toast("Системный браузер недоступен. Используй QR или телефон.")
            return
        }
        web=page
        page.isSaveEnabled=false
        page.settings.apply {
            javaScriptEnabled=true
            domStorageEnabled=true
            allowFileAccess=false
            allowContentAccess=false
            mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        val origin="https://boosty.to/"
        var previous:String?=null
        fun inspect() {
            if (web!==page || busy) return
            val cookies=CookieManager.getInstance().getCookie(origin)?.split(';')?.map(String::trim) ?: return
            val cookie=cookies.firstOrNull{it.startsWith("auth=")}?.removePrefix("auth=") ?: return
            if (cookie==previous || cookie.isBlank() || cookie=="null") return
            previous=cookie
            adopt { sessionFromWeb(URLDecoder.decode(cookie,"UTF-8"), webDeviceId(cookies)) }
        }
        page.webViewClient=object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view:WebView, request:WebResourceRequest):Boolean =
                !request.url.scheme.equals("https",true)
            override fun onPageStarted(v:WebView,url:String?,icon:Bitmap?) { inspect() }
            override fun onPageFinished(v:WebView,url:String?) { inspect() }
            override fun onLoadResource(v:WebView,url:String?) {
                if(url?.startsWith(origin)==true) inspect()
            }
        }
        val bar=LinearLayout(host)
        fun action(text:String, run:()->Unit) {
            bar.addView(Button(host).apply {setText(text);setOnClickListener {run()}})
        }
        action("Назад") { if (page.canGoBack()) page.goBack() else browser?.dismiss() }
        action("Обновить") { previous=null;page.reload() }
        action("Проверить вход") {previous=null;inspect()}
        action("Закрыть") {browser?.dismiss()}
        val content=LinearLayout(host).apply {
            orientation=LinearLayout.VERTICAL
            addView(bar)
            addView(page,LinearLayout.LayoutParams(-1,0,1f))
        }
        browser=AlertDialog.Builder(host).setView(content).create().also { d ->
            d.setOnDismissListener {
                web=null;browser=null;previous=null
                page.stopLoading()
                content.removeView(page)
                page.destroy()
            }
            d.show()
            d.window?.setLayout(-1,-1)
            page.loadUrl(origin)
        }
    }
}
