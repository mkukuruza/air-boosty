package local.tv.client

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ClickableSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import android.view.View
import android.widget.Button
import java.text.DateFormat
import java.util.Date

private fun date(timestamp:Long):String = if (timestamp<=0L) ""
    else DateFormat.getDateTimeInstance(DateFormat.MEDIUM,DateFormat.SHORT).format(Date(timestamp*1000))

internal fun MainActivity.showDetail(card:Card,detail:Detail,replace:Boolean=false) {
    val page=Panel(this,detail.title.ifBlank {card.heading})
    val live=card.kind==Kind.LIVE
    val blocked=detail.access!=Access.OPEN
    if(live) {
        if (card.meta.scheduled) {
            val starts = if (card.created > 0) "   ·   Начало ${date(card.created)}" else ""
            page.label("Эфир ещё не начался$starts   ·   Ждут ${card.meta.viewers}",16f,WARM,true)
            page.choice("Проверить, начался ли эфир") { pollScheduledLive(card, page, immediate = true) }
        } else {
            val started = if (card.created > 0) "   ·   ${date(card.created)}" else ""
            page.label("●  В эфире$started   ·   Зрителей ${card.meta.viewers}",16f,WARM,true)
            if (!blocked && detail.videos.isEmpty())
                page.choice("Обновить") { pollScheduledLive(card, page, immediate = true) }
        }
    } else {
        val caption=listOf(if(card.meta.pinned)"Закреплено" else "",date(card.created),"♥ ${card.meta.likes}")
        page.label(caption.filter{it.isNotBlank()}.joinToString("   ·   "),14f)
    }
    if (card.meta.tags.isNotEmpty()) page.label(card.meta.tags.joinToString("  "){"#$it"},14f,WARM)
    if (blocked) page.label(card.availability.ifBlank{"Только анонс"},17f,WARM,true)
    val videos=detail.videos
    if(videos.size==1) videoOptions(page,card,videos.first(),1)
    if (card.blog.isNotEmpty() && shelf.channel==null) {
        page.choice("Канал   ·   ${card.author.ifBlank{card.blog}}") { channel(card) }
    }
    render(page,card,detail.parts,skipOnlyVideo=videos.size==1)
    if(detail.parts.isEmpty() && !live) page.label(if(blocked) "Закрытая публикация" else "В публикации нет вложений")
    if(!blocked && detail.poll!=null) renderPoll(page,card,detail)
    if(live) {
        val like=page.choice((if(card.meta.liked) "Убрать отметку" else "Нравится")+"   ·   ${card.meta.likes}") {}
        like.setOnClickListener {
            like.isEnabled=false
            request({service.library.like(card)}) { result ->
                if(panel!==page) return@request
                like.isEnabled=true
                result.fold({showDetail(updateLike(card),detail,true)}, {toast(message(it))})
            }
        }
        if (blocked || card.meta.scheduled || detail.videos.isEmpty())
            page.choice("Открыть страницу эфира (QR)") { link(card.heading,card.link) }
    } else {
        page.choice("Комментарии   ·   ${card.meta.comments}") { showComments(card) }
    }
    page.choice("Поделиться") { share(card) }
    page.choice("Открыть ссылку на телефоне") { qr(card.heading,card.link) }
    page.choice("Назад",::dismissPanel)
    if (replace) replacePanel(page,true) else showPanel(page)
    if (live && card.meta.scheduled) pollScheduledLive(card, page, immediate = false)
}

private fun MainActivity.renderPoll(page:Panel,card:Card,detail:Detail) {
    val poll=detail.poll?:return
    page.label(poll.title.ifBlank{"Опрос"},20f,PAPER,true)
    val answered = poll.options.any{ it.chosen }
    page.label(if (poll.finished) "Голосование завершено   ·   ${poll.total}" else "Голосов   ·   ${poll.total}")
    val options=poll.options.filter{it.chosen}.mapTo(linkedSetOf()){it.id}
    val buttons=mutableListOf<Button>()
    fun vote(selected:Set<Long>?) {
        if(selected!=null && selected.isEmpty()){toast("Выбери вариант");return}
        buttons.forEach {it.isEnabled=false}
        request({service.library.vote(card,poll,selected)}) { result ->
            if (panel!==page) return@request
            buttons.forEach{ it.isEnabled=true }
            result.onSuccess { fresh ->
                showDetail(card,Detail(detail.id,detail.title,detail.access,fresh,detail.parts),true)
            }.onFailure {toast("Не удалось подтвердить результат. Открой пост заново.")}
        }
    }
    for(option in poll.options) {
        fun title() = buildString {
            if(option.id in options) append("✓  ")
            append(option.text)
            if (answered || poll.finished) append("   ·   ${option.fraction}%   (${option.count})")
        }
        if (poll.finished || answered) page.label(title(),16f,PAPER)
        else {
            val item=page.choice(title()){}
            buttons.add(item)
            item.setOnClickListener {
                if (!poll.multiple) vote(setOf(option.id))
                else {
                    if(!options.add(option.id)) options.remove(option.id)
                    item.text=title()
                }
            }
        }
    }
    if (!poll.finished && answered) buttons.add(page.choice("Отменить голос") { vote(null) })
    if (!poll.finished && poll.multiple && !answered)
        buttons.add(page.choice("Проголосовать") {vote(options.toSet())})
}

private fun MainActivity.render(page:Panel,card:Card,parts:List<Part>,skipOnlyVideo:Boolean=false) {
    val paragraph=SpannableStringBuilder()
    var videoNumber=0
    val photos=parts.filterIsInstance<Image>().map {it.url}.filter {it.isNotBlank()}
    fun flush() {
        if (paragraph.isNotBlank()) page.label(android.text.SpannedString(paragraph),17f,PAPER)
        paragraph.clear();paragraph.clearSpans()
    }
    fun mark(value:Any,start:Int,end:Int) {
        if (start>=0 && end>start && end<=paragraph.length)
            paragraph.setSpan(value,start,end,Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
    for(part in parts) {
        if (part is Rich) {
            val left=paragraph.length
            val shown=part.text.ifEmpty {if(part.url.isNotEmpty()) "Открыть ссылку" else ""}
            paragraph.append(shown)
            for (style in part.spans) {
                if (style.from !in shown.indices || style.length !in 1..(shown.length-style.from)) continue
                val decoration=when (style.style) {
                    0 -> StyleSpan(Typeface.BOLD)
                    2 -> StyleSpan(Typeface.ITALIC)
                    4 -> UnderlineSpan()
                    else -> continue
                }
                mark(decoration,left+style.from,left+style.from+style.length)
            }
            if (part.url.isNotEmpty()) mark(object:ClickableSpan() {
                override fun onClick(widget: View) { link(shown,part.url) }
            },left,paragraph.length)
            if(part.end || paragraph.length>8000) flush()
            continue
        }
        if (part is Smile) {
            if (part.url.isNotEmpty()) {
                flush()
                page.add(Photo(this,posters,part.url,part.name,false),dp(36))
            } else paragraph.append(part.name)
            continue
        }
        flush()
        when(part) {
            is Image -> if (part.url.isNotBlank()) {
                val photo=Photo(this,posters,part.url,"Открыть изображение").apply {
                    isFocusable=true
                    setOnClickListener {viewPhoto(photos,photos.indexOf(part.url))}
                }
                page.add(photo,(resources.displayMetrics.heightPixels*.57f).toInt())
            }
            is Video -> if (!skipOnlyVideo) videoOptions(page,card,part,++videoNumber)
            is ClipLink -> if(part.url.isNotEmpty())
                page.choice(part.title.ifEmpty{"Внешнее видео"}) {link("Видео",part.url)}
            is FilePart -> {
                val name=part.title.ifEmpty {if(part.audio)"Аудиозапись" else "Файл"}
                if (part.url.isEmpty()) {page.label("$name · Недоступно");continue}
                if (part.audio) page.choice("♫   $name"+if(part.duration>0)"   ·   ${clock(part.duration)}" else ""){openAudio(part)}
                val size=when {
                    part.bytes>=1_048_576L -> "  ·  ${part.bytes/1_048_576} МиБ"
                    part.bytes>0 -> "  ·  ${(part.bytes+1023)/1024} КиБ"
                    else -> ""
                }
                val ext=part.format.takeIf { it.isNotBlank() && it.length<=9 }
                    ?: if (part.audio) fileType(Uri.parse(part.url).lastPathSegment.orEmpty()).ifBlank{"mp3"}
                    else fileType(name.takeIf { it.contains('.') }.orEmpty())
                page.choice("Скачать   ·   $name$size"){download(Download(part.url,name,ext))}
                if(!part.audio) page.choice("Открыть на телефоне") {qr(name,part.url)}
            }
            is Unknown -> page.label("Вложение   ·   "+part.kind.ifBlank { "неизвестный формат" },14f)
            else -> Unit
        }
    }
    flush()
}

private fun MainActivity.viewPhoto(urls:List<String>, start:Int) {
    if (start !in urls.indices) return
    val dialog=Dialog(this,android.R.style.Theme_Material_NoActionBar_Fullscreen)
    val frame=android.widget.FrameLayout(this)
    val count=android.widget.TextView(this).apply {
        setTextColor(Color.WHITE)
        setBackgroundColor(0xa0000000.toInt())
        setPadding(dp(12),dp(6),dp(12),dp(6))
    }
    var index=start
    fun renderPhoto() {
        val photo=Photo(this,posters,urls[index],"Фотография ${index+1} из ${urls.size}").apply {
            isFocusable=true
            isFocusableInTouchMode=true
            setBackgroundColor(Color.BLACK)
            setOnClickListener {dialog.dismiss()}
        }
        frame.removeAllViews()
        frame.addView(photo,android.widget.FrameLayout.LayoutParams(-1,-1))
        count.text=if(urls.size>1) "‹   ${index+1} / ${urls.size}   ›" else "1 / 1"
        frame.addView(count,android.widget.FrameLayout.LayoutParams(-2,-2,android.view.Gravity.BOTTOM or android.view.Gravity.CENTER_HORIZONTAL))
        photo.requestFocus()
    }
    dialog.setOnKeyListener {_, code,e ->
        val step=when(code) {
            android.view.KeyEvent.KEYCODE_DPAD_RIGHT,android.view.KeyEvent.KEYCODE_DPAD_DOWN -> 1
            android.view.KeyEvent.KEYCODE_DPAD_LEFT,android.view.KeyEvent.KEYCODE_DPAD_UP -> -1
            else -> 0
        }
        if(step!=0 && e.action==android.view.KeyEvent.ACTION_DOWN && index+step in urls.indices) {
            index+=step;renderPhoto()
        }
        step!=0
    }
    dialog.setContentView(frame)
    dialog.show()
    renderPhoto()
}

internal fun downloadable(video:Video):List<Stream> =
    if (video.live) emptyList() else streams(video,Int.MAX_VALUE).filter {
        it.format==Format.FILE && it.source.url.startsWith("https://")
    }

internal fun MainActivity.videoDownload(video:Video,stream:Stream) {
    val url=stream.source.url
    val extension=fileType(Uri.parse(url).lastPathSegment.orEmpty()).takeIf {it in setOf("mp4","mkv","mov","webm")} ?: "mp4"
    download(Download(url,video.title.ifBlank{"Видео"}+if(stream.height>0)"_${stream.height}p" else "",extension))
}

private fun MainActivity.videoOptions(page:Panel,card:Card,video:Video,number:Int) {
    val title=video.title.ifBlank{ if(video.live) "Смотреть эфир" else "Видео $number" }
    val canChoose=video.id.isNotBlank()
    val externalFirst=canChoose && settings.external
    fun embedded() = play(card, video, forceInternal = true, showChat = video.chat != null)
    val primary = videoPlayerLabel(externalFirst, video)
    fun label(): String {
        val time = service.resume(video)
        val resume = if (time >= 1000 && !video.live) "   ·   с ${clock(time/1000)}" else ""
        return "▶   $primary   ·   $title$resume"
    }
    val option = page.choice(label()) {
        if (externalFirst) externalPlayer(card,video) else embedded()
    }
    if (!video.live && canChoose) page.onPlaybackReturn { option.text = label() }
    if (!canChoose) return
    if (externalFirst) page.choice("▶   ${videoPlayerLabel(false, video)}") { embedded() }
    else page.choice("▶   ${videoPlayerLabel(true, video)}") {externalPlayer(card,video)}
    val files=downloadable(video)
    if (files.isNotEmpty()) page.choice("Скачать запись") {
        val p=Panel(this,"Выбери файл",title)
        files.forEach { stream -> p.choice(stream.label()){videoDownload(video,stream)} }
        p.choice("Назад",::dismissPanel)
        showPanel(p)
    }
}

internal fun MainActivity.externalPlayer(card:Card,video:Video) {
    val variants = streams(video, Int.MAX_VALUE)
    if(variants.isEmpty()){toast("Нет доступной ссылки");return}
    val title=video.title.ifBlank{card.heading}
    val p = Panel(this, videoPlayerLabel(true, video), title)
    val files = variants.filter { it.format == Format.FILE }.distinctBy { it.height }
    val automatic = variants.filter { it.format != Format.FILE }
    val quality = settings.quality
    val preferred = if (quality == Int.MAX_VALUE) null else files.firstOrNull { it.height in 1..quality }
    fun option(item: Stream, label: String = item.label()) {
        val button = p.choice(label) {
            try {
                AudioService.current?.pause()
                val intent=Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(item.source.url),"video/*")
                    .putExtra("title",title).putExtra("forcename",title)
                    .putExtra("forcedirect",true).apply {
                        if (!video.live) {
                            putExtra("forceresume",true)
                            putExtra("position",service.resume(video).coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                        }
                    }
                startActivity(Intent.createChooser(intent,title))
                dismissPanel()
            } catch (_:Exception){toast("Внешний плеер недоступен")}
        }
        if (item === preferred) p.initialFocus(button)
    }
    automatic.firstOrNull()?.let { option(it) }
    files.forEach { option(it) }
    automatic.drop(1).forEachIndexed { index, stream ->
        option(stream, sourceLabel(index + 1))
    }
    if (video.live && video.chat != null) {
        p.choice("Открыть во встроенном плеере с чатом") {
            dismissPanel()
            play(card, video, forceInternal = true, showChat = true)
        }
    }
    p.choice("Назад",::dismissPanel)
    showPanel(p)
}

private fun MainActivity.showComments(card:Card) {
    val p=Panel(this,"Комментарии")
    showPanel(p)
    val ids=mutableSetOf<String>()
    val cursors=mutableSetOf<Long>()
    var pageNumber=0
    fun addItem(row:Comment,reply:Boolean) {
        if(!ids.add(row.id.ifBlank { "n${row.number}" })) return
        val heading=buildString {
            if(reply) append("↳  ")
            append(row.author)
            if(row.replyTo.isNotEmpty()) append("  →  ${row.replyTo}")
            if(row.created>0) append("     ${date(row.created)}")
        }
        p.label(heading,15f,WARM,true)
        render(p,card,row.parts)
        if(reply) return
        row.replies.items.forEach{ addItem(it,true) }
        if(row.replies.hasMore || row.replyCount>row.replies.items.size) {
            p.choice("Ответы   ·   ${row.replyCount}") { threadView(card,row) }
        }
    }
    fun load(offset:Long?) {
        val state=p.label("Загружаем комментарии…")
        val future=request({service.library.comments(card,offset)}) { answer ->
            state.visibility=View.GONE
            answer.fold({ data ->
                data.items.forEach {addItem(it,false)}
                val next=data.items.firstOrNull()?.number
                if(data.hasMore && next!=null && cursors.add(next)) {
                    val more=p.choice("Ещё комментарии") {}
                    more.setOnClickListener {more.visibility=View.GONE;load(next)}
                } else {
                    if(ids.isEmpty()) p.label("Пока нет комментариев")
                    p.choice("К публикации",::dismissPanel)
                }
            }, {
                val more=p.choice("Повторить загрузку") {}
                more.setOnClickListener {more.visibility=View.GONE;load(offset)}
            })
            if(pageNumber++==0 && panel===p) p.focusStart()
        }
        p.onClose={future.cancel(true)}
    }
    load(null)
}

private fun MainActivity.threadView(card:Card,parent:Comment) {
    val p=Panel(this,"Ответы",parent.author)
    render(p,card,parent.parts)
    showPanel(p)
    val seen=hashSetOf<Long>()
    val cursors=hashSetOf<Long>()
    fun load(offset:Long?) {
        val state=p.label("Загружаем ответы…")
        val future=request({service.library.comments(card,offset,parent.number)}) { answer ->
            state.visibility=View.GONE
            answer.fold({ data ->
                data.items.filter {seen.add(it.number)}.forEach {
                    p.label(it.author+if(it.replyTo.isNotBlank()) " → ${it.replyTo}" else "",15f,WARM,true)
                    render(p,card,it.parts)
                }
                val next=data.items.firstOrNull()?.number
                if(data.hasMore && next!=null && cursors.add(next)) {
                    val more=p.choice("Ещё ответы") {}
                    more.setOnClickListener {more.visibility=View.GONE;load(next)}
                } else p.choice("К комментариям",::dismissPanel)
            }, {
                val retry=p.choice("Повторить загрузку"){}
                retry.setOnClickListener {retry.visibility=View.GONE;load(offset)}
            })
        }
        p.onClose={future.cancel(true)}
    }
    load(null)
}
