package local.tv.client

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.widget.*

internal fun Context.dp(n:Int)=(n*resources.displayMetrics.density).toInt()

internal class Panel(context: Context, title: String, text: String="") : ScrollView(context) {
    private val stack = LinearLayout(context)
    private var first: View? = null
    var scheduledLive: Card? = null
    private var positions: MutableList<() -> Unit>? = null
    fun onPlaybackReturn(refresh: () -> Unit) {
        val actions = positions ?: mutableListOf<() -> Unit>().also { positions = it }
        actions.add(refresh)
    }
    fun refreshPositions() { positions?.forEach { it() } }
    var onClose: (() -> Unit)? = null
    private fun dp(n: Int) = context.dp(n)
    init {
        setBackgroundColor(INK)
        isFillViewport = true
        isFocusable = true
        stack.orientation = LinearLayout.VERTICAL
        stack.setPadding(dp(40),dp(24),dp(40),dp(30))
        addView(stack, LayoutParams(-1,-2))
        label(title,24f,PAPER,true)
        if (text.isNotEmpty()) label(text)
    }

    fun add(child:View,h:Int=-2) {
        stack.addView(child,LinearLayout.LayoutParams(-1,h).apply {bottomMargin=dp(9)})
    }

    fun label(value:CharSequence,size:Float=16f,fg:Int=SOFT,emphasis:Boolean=false):TextView {
        val tv=TextView(context).apply {
            text = value
            textSize = size
            if(emphasis) typeface = Typeface.create("sans-serif-medium",Typeface.NORMAL)
            setLineSpacing(dp(3).toFloat(),1f)
            setTextColor(fg)
            setLinkTextColor(WARM)
            if (value is Spanned && value.getSpans(0,value.length,android.text.style.ClickableSpan::class.java).isNotEmpty())
                movementMethod=LinkMovementMethod.getInstance()
            setPadding(0,0,0,dp(4))
        }
        add(tv)
        return tv
    }

    fun choice(label: String, action: () -> Unit):Button {
        val option = Button(context).apply {
            text = label
            textSize = 16f
            isAllCaps = false
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(18),dp(12),dp(18),dp(12))
            setOnClickListener { action() }
            fun style(focused: Boolean) {
                setTextColor(if (focused) INK else PAPER)
                background = GradientDrawable().also {
                    it.cornerRadius = dp(8).toFloat()
                    it.setColor(if (focused) WARM else PANEL)
                }
            }
            style(false)
            setOnFocusChangeListener { _,focused -> style(focused) }
        }
        if (first == null) first = option
        add(option)
        return option
    }
    fun initialFocus(button: Button) { first = button }

    fun focusStart() {
        if (!isShown) return
        if (height>0 && (first?.top ?: 0)>height*.7f) {
            requestFocus()
            scrollTo(0,0)
        } else if (first?.requestFocus() != true) {
            // The first remote action must remain deterministic after a touch interaction.
            first?.requestFocusFromTouch() ?: requestFocus()
        }
    }
    fun index() = stack.indexOfChild(findFocus())
    fun resume(index:Int, y:Int) {
        post {
            if (!isShown) return@post
            if (index>=0 && index<stack.childCount) stack.getChildAt(index).requestFocus()
            else requestFocus()
            scrollTo(0,y)
        }
    }
}

internal class Photo(
    ctx: Context, posters:Posters, private val url:String,
    title:String, private val large:Boolean = true
): ImageView(ctx) {
    private val slot=posters.Slot { setImageBitmap(slotValue()) }
    private fun slotValue():Bitmap? = slot.bitmap
    private val visibleArea=android.graphics.Rect()
    private val onScroll=ViewTreeObserver.OnScrollChangedListener { refresh() }
    init {
        contentDescription=title
        scaleType=ScaleType.FIT_CENTER
        setBackgroundColor(PANEL)
    }
    private fun refresh() {
        if(getLocalVisibleRect(visibleArea)) {
            slot.bind(url,large)
            slot.bitmap?.let(::setImageBitmap)
        } else {
            slot.bind("")
            setImageDrawable(null)
        }
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnScrollChangedListener(onScroll)
        post { if (isAttachedToWindow) refresh() }
    }
    override fun onDetachedFromWindow() {
        if(viewTreeObserver.isAlive) viewTreeObserver.removeOnScrollChangedListener(onScroll)
        slot.bind("")
        setImageDrawable(null)
        super.onDetachedFromWindow()
    }
}
