package local.tv.client

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Intent
import android.net.Uri
import android.webkit.CookieManager
import android.webkit.WebStorage
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

internal fun MainActivity.actionsMenu() {
    val menu=Panel(this,"Действия")
    menu.choice("Подписки   ·   Каналы") {dismissAll();switch(1)}
    menu.choice("Эфиры") {dismissAll();switch(2)}
    menu.choice("Лента") {dismissAll();switch(0)}
    if(shelf.current!=null) menu.choice("Открыть выбранную запись") {
        dismissPanel()
        openSelected()
    }
    menu.choice("Поиск") {dismissPanel();search()}
    if (!shelf.authors && !shelf.liveOnly) menu.choice("Фильтр и порядок") {dismissPanel();filters(shelf.filter)}
    menu.choice("Обновить") {dismissPanel();refresh()}
    user?.blog?.takeIf(String::isNotBlank)?.let { slug ->
        menu.choice("Мой блог") {channel(Card(slug,"Мой блог",user?.name.orEmpty(),slug,"",0,Access.OPEN,Kind.CHANNEL,0))}
    }
    if (AudioService.current!=null) menu.choice("Сейчас играет",::audioPanel)
    menu.choice("События",::notices)
    menu.choice("Настройки",::settingsPanel)
    menu.choice("Назад",::dismissPanel)
    showPanel(menu)
}

internal fun MainActivity.settingsPanel() {
    val p=Panel(this,"Настройки",user?.name.orEmpty())
    p.choice("Плеер по умолчанию   ·   " + if(settings.external) "Внешний" else "Встроенный") {
        settings.external=!settings.external
        dismissPanel();settingsPanel()
    }
    p.choice("Масштаб   ·   " + settings.scale.label) {
        val scales=Panel(this,"Масштаб видео")
        Scale.entries.forEach { item -> scales.choice((if (settings.scale==item) "✓  " else "")+item.label){
            settings.scale=item
            dismissPanel();dismissPanel();settingsPanel()
        }}
        showPanel(scales)
    }
    p.choice("Качество   ·   " + if (settings.quality==Int.MAX_VALUE)"Авто" else "До ${settings.quality}p") {
        val q=Panel(this,"Предпочтительное качество")
        listOf(Int.MAX_VALUE,2160,1440,1080,720,480,360,240,144).forEach { value ->
            q.choice(if (value==Int.MAX_VALUE) "Авто" else "До ${value}p") {
                settings.quality=value
                dismissPanel();dismissPanel();settingsPanel()
            }
        }
        showPanel(q)
    }
    p.choice("Скорость записи   ·   ${service.speed}×") {
        val speeds=Panel(this,"Скорость воспроизведения")
        SPEEDS.forEach { rate -> speeds.choice((if(rate==service.speed)"✓  " else "")+"${rate}×") {
            service.speed=rate
            dismissPanel();dismissPanel();settingsPanel()
        }}
        showPanel(speeds)
    }
    p.choice(if(settings.dark)"Включить светлую тему" else "Включить тёмную тему",::changePalette)
    p.choice("Файлы в загрузках") {
        try { startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)) }
        catch (_:Exception){ toast("Системное приложение загрузок недоступно") }
    }
    p.choice("Открыть видео с устройства",::chooseFile)
    p.choice("Помощь и сведения") {
        val info=Panel(this,"Об этом клиенте",
            "Air Boosty · Android · ${packageManager.getPackageInfo(packageName,0).versionName}\n\n"+
            "Идея приложения — BoostBuddy, автор Артём Слинкин.\n\n"+
            "↑ на первой строке открывает панель. Кнопка воспроизведения открывает видео. "+
            "Во встроенном плеере OK ставит на паузу и продолжает просмотр. ↑ открывает настройки, ↓ показывает время и качество, ← и → перематывают запись. На телефоне двойное касание перематывает запись.")
        info.choice("Обсуждение оригинального проекта") { link("Обсуждение BoostBuddy","https://4pda.to/forum/index.php?showtopic=1085976") }
        info.choice("Поддержать автора оригинала") { link("Поддержка автора BoostBuddy","https://yoomoney.ru/fundraise/13LKN6UNV5C.240629") }
        info.choice("Состояние соединения") {
            val status=Panel(this,"Соединение",service.health().replace("TV_STATUS ","")
                .replace("profile=","Профиль   ").replace(" subscriptions=","\nПодписки   ").replace(" feed=","\nЛента   "))
            status.choice("Назад",::dismissPanel)
            showPanel(status)
        }
        info.choice("Назад",::dismissPanel)
        showPanel(info)
    }
    p.choice("Выйти из аккаунта") {
        AlertDialog.Builder(this).setTitle("Выйти из Boosty?")
            .setMessage("Для повторного входа потребуется подтверждение на другом устройстве или по телефону.")
            .setNegativeButton("Остаться",null).setPositiveButton("Выйти") {_,_->
                request({ service.signOut() }, false) { result ->
                    result.fold({
                        // Some TV firmwares do not ship a working WebView provider.
                        val cookies = runCatching { CookieManager.getInstance().removeAllCookies(null) }
                        val storage = runCatching { WebStorage.getInstance().deleteAllData() }
                        loginNeeded()
                        if (cookies.isFailure || storage.isFailure)
                            toast("Вы вышли из приложения. Не удалось очистить данные веб-входа.")
                    },{toast("Не удалось выйти. Попробуй ещё раз.")})
                }
            }.show()
    }
    p.choice("Назад",::dismissPanel)
    showPanel(p)
}

internal fun MainActivity.search() {
    val before=shelf.filter
    inputDialog(if(shelf.authors)"Поиск в подписках" else "Поиск публикаций",
        "Введи запрос",before.search,accept="Искать") { raw ->
        applyFilter(before.copy(search=raw.take(256)))
    }
}

private fun dateName(time:Long?)=time?.let {DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(it*1000))} ?: "Любая"

private fun MainActivity.date(time: Long?, until:Boolean, result:(Long)->Unit) {
    val cal=Calendar.getInstance()
    if(time!=null) cal.timeInMillis=time*1000L
    DatePickerDialog(this,{_,year,month,day ->
        cal.clear()
        cal.set(year,month,day,0,0,0)
        if (until) cal.add(Calendar.DATE,1)
        result(cal.timeInMillis/1000 - if (until)1 else 0)
    },cal.get(Calendar.YEAR),cal.get(Calendar.MONTH),cal.get(Calendar.DAY_OF_MONTH)).show()
}

internal fun MainActivity.filters(initial:Filter) {
    var selected=initial
    val p=Panel(this,"Фильтр")
    val order = p.choice("") {}
    fun label() {
        order.text=if (selected.search.isNotBlank()) "Порядок определяет поиск"
            else if (selected.oldest)"Сначала старые" else "Сначала новые"
        order.isEnabled=selected.search.isBlank()
    }
    label()
    order.setOnClickListener { selected=selected.copy(oldest=!selected.oldest);label() }
    if(selected.search.isNotBlank()) {
        val query=p.choice("Снять поиск «${selected.search}»") {}
        query.setOnClickListener {selected=selected.copy(search="");query.visibility=android.view.View.GONE;label()}
    }
    val scope=p.choice(selected.gate.label){}
    scope.setOnClickListener {
        val options=Gate.entries
        AlertDialog.Builder(this).setTitle("Доступ").setItems(options.map{it.label}.toTypedArray()){_,i->
            selected=selected.copy(gate=options[i])
            scope.text=selected.gate.label
        }.show()
    }
    fun tagName()="Теги   ·   "+ selected.tags.joinToString { it.title }.ifEmpty { "Все" }
    val tags=p.choice(tagName()){}
    tags.setOnClickListener {
        selectTags(selected.tags) { items -> selected=selected.copy(tags=items);tags.text=tagName() }
    }
    val from=p.choice("С   ·   "+dateName(selected.from)){}
    from.setOnClickListener { date(selected.from,false) {selected=selected.copy(from=it);from.text="С   ·   "+dateName(it)} }
    val until=p.choice("По   ·   "+dateName(selected.until)){}
    until.setOnClickListener { date(selected.until,true) {selected=selected.copy(until=it);until.text="По   ·   "+dateName(it)} }
    p.choice("За всё время") {
        selected=selected.copy(from=null,until=null)
        from.text="С   ·   Любая"
        until.text="По   ·   Любая"
    }
    p.choice("Применить") {
        if ((selected.from ?: 0L) > (selected.until ?: Long.MAX_VALUE)) toast("Начало периода позже окончания")
        else applyFilter(selected)
    }
    p.choice("Сбросить всё") {applyFilter(Filter())}
    p.choice("Отмена",::dismissPanel)
    showPanel(p)
}

private fun MainActivity.selectTags(before:List<Tag>, accept:(List<Tag>)->Unit) {
    val p=Panel(this,"Выбор тегов")
    val chosen=before.associateByTo(linkedMapOf()){it.id}
    val shown=hashSetOf<String>()
    val cursors=hashSetOf<String>()
    val done=p.choice("Применить   ·   ${chosen.size}") {dismissPanel();accept(chosen.values.toList())}
    p.choice("Снять все") {dismissPanel();accept(emptyList())}
    val blog=shelf.channel?.blog
    showPanel(p)
    fun load(cursor:String) {
        val state=p.label("Загрузка…")
        val handle=request({service.library.tags(blog,cursor)}) { result ->
            if (panel!==p) return@request
            state.visibility=android.view.View.GONE
            result.fold({ page ->
                cursors.add(cursor)
                page.items.forEach { tag ->
                    if (!shown.add(tag.id)) return@forEach
                    fun caption()=(if(tag.id in chosen) "✓  " else "")+tag.title
                    val b=p.choice(caption()){}
                    b.setOnClickListener {
                        if(chosen.remove(tag.id)==null) chosen[tag.id]=tag
                        b.text=caption()
                        done.text="Применить   ·   ${chosen.size}"
                    }
                }
                if(page.next.isNotEmpty() && page.next !in cursors) {
                    val more=p.choice("Ещё теги"){}
                    more.setOnClickListener {more.visibility=android.view.View.GONE;load(page.next)}
                }
                if (shown.isEmpty()) p.label("Нет тегов")
            }, {
                val retry=p.choice("Повторить загрузку"){}
                retry.setOnClickListener{retry.visibility=android.view.View.GONE;load(cursor)}
            })
        }
        p.onClose={handle.cancel(true)}
    }
    load("")
}

internal fun MainActivity.notices() {
    val p=Panel(this,"События")
    val state=p.label("Загрузка…")
    showPanel(p)
    val job=request({service.library.notices()}) { result ->
        if (panel!==p) return@request
        result.fold({data ->
            state.visibility=android.view.View.GONE
            if(data.isEmpty()) p.label("Нет событий")
            data.filter{it.blog.isNotBlank()}.forEach { item ->
                val action=if (item.kind=="video_stream_start") "Начало эфира" else "Событие"
                p.choice((if(item.read)"" else "●  ")+"${item.title}   ·   $action   ·   ${dateName(item.created)}") {
                    channel(Card(item.blog,item.title,"",item.blog,"",0,Access.OPEN,Kind.CHANNEL,0))
                }
            }
        },{state.text=message(it)})
        p.choice("Назад",::dismissPanel)
        p.focusStart()
    }
    p.onClose={job.cancel(true)}
}

internal fun MainActivity.link(title:String,url:String) {
    val uri=Uri.parse(url)
    if(uri.scheme !in setOf("https","http") || uri.host==null || uri.userInfo!=null) {
        toast("Ссылка недоступна")
        return
    }
    val tv=packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    if (!tv) try {startActivity(Intent(Intent.ACTION_VIEW,uri));return} catch (_:Exception) {}
    qr(title,url)
}

internal fun MainActivity.share(card:Card) {
    try {startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
        type="text/plain"
        putExtra(Intent.EXTRA_TEXT,card.link)
    },"Поделиться"))} catch (_:Exception) { qr(card.heading,card.link) }
}
