package local.tv.client

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private const val ROWS = 6

internal class Shelf(val channel: Card? = null, val authors: Boolean = false, val liveOnly:Boolean = false) {
    var filter = Filter()
    // Build the index once per replacement. Appending a page touches only its new or changed rows.
    private var cards = ArrayList<Card>()
    private var positions = HashMap<String, Int>()
    var items: List<Card>
        get() = cards
        set(value) {
            cards = ArrayList(value.size)
            positions = HashMap(value.size)
            mergePage(value)
        }

    private fun mergePage(page: List<Card>) {
        for (card in page) {
            val index = positions[card.key]
            if (index != null) cards[index] = card
            else {
                positions[card.key] = cards.size
                cards.add(card)
            }
        }
    }
    var revision = 0
    var pending: java.util.concurrent.Future<*>? = null
    var live: Card? = null
    var next = ""
    var selected = 0
    var first = 0
    var loading = false
    var loaded = false
    var message = ""
    val seen = mutableSetOf<String>()
    val current get() = items.getOrNull(selected)
    fun move(offset: Int): Boolean {
        val nextIndex = (selected + offset).coerceIn(0, items.lastIndex.coerceAtLeast(0))
        if (nextIndex == selected) return false
        selected = nextIndex
        moveToSelection()
        return true
    }
    fun accept(page: Page, append: Boolean) {
        val id = current?.key
        val cursor = next
        if (!append) seen.clear() else seen.add(cursor)
        if (append) mergePage(page.cards) else items = page.cards
        next = page.next.takeUnless { it in seen }.orEmpty()
        selected = positions[id] ?: 0
        moveToSelection()
        loaded = true
        message = ""
    }
    fun moveToSelection() {
        first = first.coerceIn((selected-ROWS+1).coerceAtLeast(0),selected)
            .coerceAtMost((items.size-ROWS).coerceAtLeast(0))
    }
}

internal class FeedView(
    context: Context,
    private val posters: Posters,
    private val activate: (Card?) -> Unit,
    private val switch: (Int) -> Unit,
    private val refresh: () -> Unit,
    private val prefetch: () -> Unit,
    private val action: (Int) -> Unit
) : ViewGroup(context) {
    private var shelf = Shelf()
    private var scale = 1f
    private var top = 0
    private var leftEdge = 0
    private var rowHeight = 1
    private var rowWidth = 1
    private val date = SimpleDateFormat("d MMM", Locale.forLanguageTag("ru"))
    private val logo = Path()
    private val art = RectF()
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val pool = Array(ROWS) { Cell(context) }
    private val cover = posters.Slot { invalidate() }
    private val updateCover = Runnable { cover.bind(shelf.current?.poster.orEmpty(), true) }
    private var selectedCard: Card? = null
    private var previewCaption = ""
    private var firstLine = ""
    private var secondLine = ""
    private var previewMeta = ""
    private var pageNumber = ""
    private var lastPosition = -1
    private var lastCount = -1
    private var lastHasMore = false
    private var downY = 0f
    private var drag = false
    private val tabs = listOf("Лента","Подписки","Эфиры")
    private val tabStarts = intArrayOf(50,168,344)
    private val tabCount get()=if(shelf.channel==null) tabs.size else 1
    private val currentTab get()=when {shelf.liveOnly->2;shelf.authors->1;else->0}
    private val buttons = listOf("Поиск","Фильтр","Обновить","Ещё")
    private var tool = -1
    private fun pickTool() {
        when {
            tool<0 -> return
            tool>=tabCount -> action(tool-tabCount)
            shelf.channel!=null -> switch(-1)
            else -> switch(tool)
        }
    }
    private val controlX get()=width-leftEdge-472*scale
    fun leaveBar():Boolean {
        if (tool<0) return false
        tool=-1
        invalidate()
        return true
    }
    fun palette() {
        setBackgroundColor(INK)
        repaint(true)
    }

    private inner class Cell(context: Context) : View(context) {
        val image = posters.Slot {
            invalidate()
            if (card === shelf.current) this@FeedView.invalidate()
        }
        private var heading = ""
        private var author = ""
        private var stamp = ""
        private val thumb = RectF()
        var card: Card? = null
            private set
        fun bind(value: Card?, resized: Boolean = false) {
            if (!resized && card === value) return
            card = value
            image.bind(value?.poster.orEmpty())
            if (value != null) {
                val space = rowWidth - 172 * scale
                heading = value.heading.fit(textInk(20*scale, bold=true), space)
                author = listOf(value.author.takeIf { it != value.title }.orEmpty(),
                    if (value.created > 0) date.format(Date(value.created*1000)) else "",
                    if (value.meta.pinned) "Закреплено" else "", value.availability)
                    .filter(String::isNotBlank).joinToString("  ·  ").fit(textInk(15*scale), space)
                stamp = when {
                    value.kind == Kind.LIVE -> if (value.meta.scheduled) "СКОРО" else "ЭФИР"
                    value.kind == Kind.PHOTO -> "ФОТО"
                    value.kind == Kind.AUDIO -> if (value.duration>0) "♫ "+clock(value.duration) else "♫"
                    value.kind == Kind.VIDEO && value.duration > 0 -> clock(value.duration)
                    value.kind == Kind.VIDEO -> "▶"
                    else -> ""
                }
            }
            invalidate()
        }
        override fun onDraw(c: Canvas) {
            val item = card ?: return
            val unit = scale
            val h = height.toFloat()
            thumb.set(12*unit,h*.12f,132*unit,h*.88f)
            c.poster(image.bitmap, thumb, ink, item.key, 6*unit)
            if (stamp.isNotBlank()) {
                val label = textInk(12*unit,bold=true)
                val right = thumb.right - 4*unit
                val y = thumb.bottom - 4*unit
                val w = label.measureText(stamp)
                ink.color = if (item.kind == Kind.LIVE) 0xffc53643.toInt() else 0xe011151b.toInt()
                c.drawRoundRect(right-w-12*unit, y-20*unit, right,y,4*unit,4*unit,ink)
                c.drawText(stamp,right-w-6*unit,y-5*unit,label)
            }
            c.drawText(heading,150*unit,if (author.isBlank()) h*.58f else h*.47f,textInk(20*unit,bold=true))
            c.drawText(author,150*unit,h*.76f,textInk(15*unit,SOFT))
        }
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(INK)
        isFocusable = true
        isFocusableInTouchMode = true
        if (android.os.Build.VERSION.SDK_INT >= 26) setDefaultFocusHighlightEnabled(false)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        pool.forEach { addView(it) }
    }

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        val height = MeasureSpec.getSize(h)
        scale = minOf(width/1280f,height/720f)
        rowWidth = (width*.53f).toInt()
        leftEdge = (width*.04f).toInt()
        top = (height*.146f).toInt()
        rowHeight = (height*.772f/ROWS).toInt().coerceAtLeast(1)
        pool.forEach {
            it.measure(MeasureSpec.makeMeasureSpec(rowWidth,MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(rowHeight,MeasureSpec.EXACTLY))
        }
        setMeasuredDimension(width,height)
    }

    override fun onLayout(changed: Boolean, l: Int,t: Int,r: Int,b: Int) {
        pool.forEach { it.layout(leftEdge, top, leftEdge+rowWidth,top+rowHeight) }
        repaint(changed)
    }

    fun show(value: Shelf) {
        shelf = value
        if (width > 0) repaint()
        if (value.items.isEmpty()) invalidate()
    }

    fun pauseImages() {
        removeCallbacks(updateCover)
        cover.bind("")
        selectedCard = null
        pool.forEach { it.bind(null) }
    }

    // A late poster or focus change can redraw the preview without changing its text.
    private fun formatPreview(item: Card) {
        val unit = scale
        val available = width - 2*leftEdge - rowWidth - 40*unit
        val caption = when {
            item.kind==Kind.CHANNEL -> "КАНАЛ"
            item.access!=Access.OPEN -> "АНОНС"
            item.kind==Kind.LIVE -> if (item.meta.scheduled) "СКОРО" else "ПРЯМОЙ ЭФИР"
            item.kind==Kind.PHOTO -> "ФОТОГРАФИИ"
            item.kind==Kind.AUDIO -> "АУДИО"
            item.kind==Kind.VIDEO -> "ВИДЕО"
            else -> "ПУБЛИКАЦИЯ"
        }
        val tag = when {
            item.meta.pinned -> "ЗАКРЕПЛЕНО"
            item.meta.tags.size >= 2 -> "#${item.meta.tags[0]}   #${item.meta.tags[1]}"
            item.meta.tags.isNotEmpty() -> "#${item.meta.tags[0]}"
            else -> ""
        }
        previewCaption = (if (tag.isEmpty()) caption else "$caption   ·   $tag")
            .fit(textInk(14*unit,WARM,true), available)
        val label = textInk(26*unit,bold=true)
        val title = item.heading.replace('\n',' ').replace('\r',' ')
        var n=label.breakText(title,true,available,null)
        if (n<title.length && n>0) {
            val space=title.lastIndexOf(' ',n)
            if(space>n/2) n=space
            if (n>0 && title[n-1].isHighSurrogate()) n--
        }
        firstLine = title.take(n)
        secondLine = if (n == title.length) "" else title.substring(n).trim().fit(label,available)
        val meta = when {
            item.kind==Kind.CHANNEL -> item.blog
            item.access!=Access.OPEN -> item.availability
            item.kind==Kind.LIVE -> "Зрителей  ${item.meta.viewers}     ·     Нравится  ${item.meta.likes}"
            else -> "${item.author}   ·   ♥ ${item.meta.likes}    ·   Комментарии  ${item.meta.comments}"
        }
        previewMeta = meta.fit(textInk(16*unit,SOFT),available)
    }

    private fun repaint(resize: Boolean = false) {
        for (n in 0 until ROWS) {
            val i = n + shelf.first
            val cell = pool[i % ROWS]
            cell.bind(shelf.items.getOrNull(i), resize)
            cell.translationY = (n*rowHeight).toFloat()
        }
        val item = shelf.current
        val changed = selectedCard !== item
        if ((changed || resize) && item != null) formatPreview(item)
        if (changed) {
            selectedCard = item
            removeCallbacks(updateCover)
            cover.bind("")
            if (item != null && item.poster.isNotBlank() && !cover.cached(item.poster, true))
                postDelayed(updateCover,140)
        }
        val hasMore = shelf.next.isNotEmpty()
        if (changed || lastPosition != shelf.selected || lastCount != shelf.items.size || lastHasMore != hasMore) {
            lastPosition = shelf.selected
            lastCount = shelf.items.size
            lastHasMore = hasMore
            pageNumber = "${lastPosition+1} / $lastCount" + if (hasMore) "+" else ""
            contentDescription = item?.let { "${it.heading}, ${it.author}, ${shelf.selected+1} из ${shelf.items.size}" }
                ?: shelf.message
        }
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val unit = scale
        val x = leftEdge.toFloat()
        val baseline = top*.62f
        ink.color = WARM
        logo.apply {
            rewind()
            moveTo(x+3*unit,baseline-23*unit)
            lineTo(x+3*unit,baseline+3*unit)
            lineTo(x+25*unit,baseline-10*unit)
            close()
        }
        c.drawPath(logo,ink)
        if (shelf.channel != null) {
            c.drawText("‹  ${shelf.channel?.heading.orEmpty()}".fit(textInk(25*unit,bold=true),width*.43f),x+50*unit,baseline,textInk(25*unit,if(tool==0) WARM else PAPER,true))
        } else {
            tabs.forEachIndexed { index, label ->
                val active = currentTab == index
                val px=x+tabStarts[index]*unit
                val paint = textInk(24*unit, when {tool==index->INK; active->PAPER;else->SOFT}, active || tool==index)
                ink.color=WARM
                if(tool==index) c.drawRoundRect(px-10*unit,baseline-32*unit,px+paint.measureText(label)+10*unit,baseline+11*unit,9*unit,9*unit,ink)
                c.drawText(label,px,baseline,paint)
                if (active && tool!=index) c.drawRoundRect(px,baseline+10*unit,px+paint.measureText(label),baseline+14*unit,2*unit,2*unit,ink)
            }
        }
        val right = width-x
        val info = textInk(16*unit,SOFT)
        buttons.forEachIndexed { n,name ->
            val at=controlX+n*118*unit
            val enabled = (!shelf.authors && !shelf.liveOnly) || n!=1
            val on = (n==1 && shelf.filter.active) || (n==0 && shelf.filter.search.isNotBlank())
            if (tool==n+tabCount) {
                ink.color=WARM
                c.drawRoundRect(at,baseline-30*unit,at+116*unit,baseline+12*unit,8*unit,8*unit,ink)
            }
            val p=textInk(17*unit,when {
                n+tabCount==tool -> INK
                !enabled -> RULE
                on -> WARM
                else -> PAPER
            },n+tabCount==tool || on)
            c.drawText(name,at+(116*unit-p.measureText(name))/2,baseline-2*unit,p)
        }
        val item = shelf.current
        if (item == null) {
            val msg = shelf.message.ifBlank { if (shelf.loading) "Загружаем…" else if(shelf.liveOnly) "Сейчас нет активных эфиров" else "Пока здесь пусто" }
            val p=textInk(26*unit,bold=true)
            c.drawText(msg.fit(p,right-x), x,height*.47f,p)
            if (!shelf.loading) c.drawText(if(shelf.liveOnly)"OK   Обновить" else "OK   Повторить",x,height*.55f,textInk(19*unit,WARM,true))
        } else {
            val y = (top+(shelf.selected-shelf.first)*rowHeight).toFloat()
            ink.color=if(tool<0) EMPHASIS else PANEL
            c.drawRoundRect(x,y,x+rowWidth,y+rowHeight,12*unit,12*unit,ink)
            ink.color=if(tool<0) WARM else SOFT
            c.drawRoundRect(x,y+14*unit,x+4*unit,y+rowHeight-14*unit,2*unit,2*unit,ink)
            val start = x+rowWidth+40*unit
            val available=right-start
            art.set(start,top.toFloat(),right,top+minOf(available*9/16, height*.375f))
            c.poster(cover.bitmap ?: pool[shelf.selected%ROWS].image.bitmap,art,ink,item.key,12*unit)
            c.drawText(previewCaption,start,art.bottom+35*unit,textInk(14*unit,WARM,true))
            val label = textInk(26*unit,bold=true)
            c.drawText(firstLine,start,art.bottom+74*unit,label)
            if (secondLine.isNotEmpty()) c.drawText(secondLine,start,art.bottom+106*unit,label)
            c.drawText(previewMeta,start,art.bottom+140*unit,info)
            val action = when {
                item.kind==Kind.CHANNEL -> "Открыть канал"
                item.access!=Access.OPEN -> "Открыть анонс"
                item.kind==Kind.LIVE -> "К эфиру"
                item.kind==Kind.PHOTO -> "Смотреть фото"
                item.kind==Kind.AUDIO -> "Открыть аудио"
                item.kind==Kind.VIDEO -> "Открыть видео"
                else -> "Читать"
            }
            val buttonY = (top+ROWS*rowHeight)-60*unit
            val type = textInk(18*unit, INK,true)
            ink.color = WARM
            c.drawRoundRect(start,buttonY,start+type.measureText(action)+88*unit,buttonY+50*unit,10*unit,10*unit,ink)
            c.drawText("OK",start+18*unit,buttonY+31*unit,textInk(15*unit,INK,true))
            c.drawText(action,start+58*unit,buttonY+32*unit,type)
        }
        val page = when {
            shelf.loading -> "Загрузка…"
            item == null -> ""
            else -> pageNumber
        }
        val hint=when {
            shelf.message.isNotBlank() && item!=null -> shelf.message
            shelf.filter.search.isNotEmpty() -> "Поиск   «${shelf.filter.search}»"
            tool>=0 -> "←  →   Действия            ↓   К записям"
            shelf.channel!=null -> "Назад   К списку                 Меню   Действия"
            else -> "←  →   Разделы                 ↑  ↓   Выбор                 Меню   Действия"
        }
        val widthHint=right-x-info.measureText(page)-30*unit
        c.drawText(hint.fit(info,widthHint),x,height-20*unit,info)
        c.drawText(page,right-info.measureText(page),height-20*unit,info)
    }

    private fun move(delta: Int) {
        if (shelf.move(delta)) repaint()
        if (delta>0 && shelf.selected>=shelf.items.size-3) prefetch()
    }

    override fun onKeyDown(code: Int, event: KeyEvent): Boolean {
        if (tool>=0) {
            when(code) {
                KeyEvent.KEYCODE_DPAD_LEFT -> tool = (tool+tabCount+buttons.size-1)%(tabCount+buttons.size)
                KeyEvent.KEYCODE_DPAD_RIGHT -> tool = (tool+1)%(tabCount+buttons.size)
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if(shelf.channel==null && tool in tabs.indices && tool!=currentTab) pickTool()
                    tool=-1
                }
                KeyEvent.KEYCODE_DPAD_UP -> return true
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    if(event.repeatCount==0) pickTool()
                    return true
                }
                else -> return super.onKeyDown(code,event)
            }
            invalidate()
            return true
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_DOWN -> move(1)
            KeyEvent.KEYCODE_DPAD_UP -> {
                if(shelf.selected==0 && event.repeatCount==0) {tool=currentTab;invalidate()} else move(-1)
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> if (event.repeatCount==0)
                switch(when {shelf.channel!=null -> -1;shelf.authors->0;else->1})
            KeyEvent.KEYCODE_DPAD_RIGHT -> if (event.repeatCount==0)
                switch(if(shelf.channel!=null) 1 else (currentTab+1)%tabs.size)
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER ->
                if (event.repeatCount==0) performClick()
            KeyEvent.KEYCODE_MENU,KeyEvent.KEYCODE_SETTINGS -> if (event.repeatCount==0) action(3)
            KeyEvent.KEYCODE_SEARCH -> if (event.repeatCount==0) action(0)
            KeyEvent.KEYCODE_MEDIA_PLAY,KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> if(event.repeatCount==0) action(4)
            KeyEvent.KEYCODE_REFRESH -> if (event.repeatCount==0) refresh()
            else -> return super.onKeyDown(code,event)
        }
        return true
    }
    override fun performClick(): Boolean {
        super.performClick()
        activate(shelf.current)
        return true
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when(event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {leaveBar();downY=event.y;drag=false}
            MotionEvent.ACTION_MOVE -> if (abs(downY-event.y)>rowHeight*.65) {
                move(if (downY>event.y) 1 else -1)
                downY=event.y
                drag=true
            }
            MotionEvent.ACTION_UP -> if (!drag) {
                when {
                    event.y<top && event.x>=controlX -> action(((event.x-controlX)/(118*scale)).toInt().coerceIn(0,3))
                    event.y<top -> switch(when {
                        shelf.channel!=null -> -1
                        event.x<leftEdge+155*scale -> 0
                        event.x<leftEdge+330*scale -> 1
                        else -> 2
                    })
                    event.y>=top+ROWS*rowHeight -> refresh()
                    event.x<leftEdge+rowWidth && shelf.items.isNotEmpty() -> {
                        val i=shelf.first+(event.y.toInt()-top)/rowHeight
                        if(i in shelf.items.indices) { move(i-shelf.selected); performClick() }
                    }
                    else -> performClick()
                }
            }
        }
        return true
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isScrollable=true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
    }
    override fun performAccessibilityAction(action: Int, args: Bundle?): Boolean {
        when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> move(1)
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> move(-1)
            AccessibilityNodeInfo.ACTION_CLICK -> performClick()
            else -> return super.performAccessibilityAction(action,args)
        }
        return true
    }
}
