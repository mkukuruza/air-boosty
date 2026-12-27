package local.tv.client

import android.graphics.*
import android.text.TextPaint
import android.text.TextUtils
import android.util.LongSparseArray
import java.util.Locale

internal var INK = 0xff101419.toInt()
internal var PAPER = 0xfff5f6f7.toInt()
internal var SOFT = 0xffadb8c6.toInt()
internal var WARM = 0xffff8958.toInt()
internal var PANEL = 0xff1f2732.toInt()
internal var EMPHASIS = 0xff303e4c.toInt()
internal var RULE = 0xff2a343e.toInt()
internal fun setPalette(dark:Boolean) {
    INK = if (dark) 0xff101419.toInt() else 0xfff4f5f6.toInt()
    PAPER = if (dark) 0xfff5f6f7.toInt() else 0xff17202a.toInt()
    SOFT = if (dark) 0xffadb8c6.toInt() else 0xff475564.toInt()
    WARM = if (dark) 0xffff8958.toInt() else 0xffa8420a.toInt()
    PANEL = if (dark) 0xff1f2732.toInt() else 0xffe4e8ed.toInt()
    EMPHASIS = if (dark) 0xff303e4c.toInt() else 0xfff4dccd.toInt()
    RULE = if (dark) 0xff2a343e.toInt() else 0xffcbd5dd.toInt()
}
// All paints are used read-only by the UI thread. Reuse typefaces across D-pad repeats.
private val fonts=LongSparseArray<TextPaint>()
private val normalFace by lazy { Typeface.create("sans-serif",Typeface.NORMAL) }
private val boldFace by lazy { Typeface.create("sans-serif-medium",Typeface.NORMAL) }
private val tones=intArrayOf(0xff2f5056.toInt(),0xff49405a.toInt(),0xff224566.toInt(),0xff514138.toInt())
private val outline by lazy { Path() }
private val posterBounds by lazy { RectF() }

internal fun textInk(px:Float,colorValue:Int=PAPER,bold:Boolean=false):TextPaint {
    val sizeBits=(if(bold) -px else px).toRawBits().toLong()
    val key=(sizeBits shl 32) or (colorValue.toLong() and 0xffff_ffffL)
    fonts[key]?.let { return it }
    if (fonts.size()>=80) fonts.clear()
    return TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize=px
        color=colorValue
        typeface=if (bold) boldFace else normalFace
        fonts.put(key,this)
    }
}

internal fun String.fit(p: TextPaint, max: Float): String =
    TextUtils.ellipsize(replace('\r', ' ').replace('\n', ' '), p, max.coerceAtLeast(1f), TextUtils.TruncateAt.END).toString()

internal fun clock(seconds: Long): String {
    val s = seconds.coerceAtLeast(0L)
    return if (s >= 3600) String.format(Locale.ROOT,"%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.ROOT,"%d:%02d", s / 60, s % 60)
}

internal fun Canvas.poster(b: Bitmap?, rect: RectF, brush: Paint, seed: String, radius: Float) {
    val old = save()
    outline.rewind()
    outline.addRoundRect(rect,radius,radius,Path.Direction.CW)
    clipPath(outline)
    if (b == null) {
        brush.color = tones[seed.hashCode() and 3]
        drawRect(rect, brush)
        brush.color = 0x15ffffff
        drawCircle(rect.right, rect.top, rect.height() * .86f, brush)
        drawCircle(rect.left, rect.bottom, rect.height() * .5f, brush)
    } else {
        brush.color = Color.WHITE
        val scale = maxOf(rect.width() / b.width, rect.height() / b.height)
        val x = rect.centerX() - b.width * scale / 2f
        val y = rect.centerY() - b.height * scale / 2f
        posterBounds.set(x, y, x + b.width * scale, y + b.height * scale)
        drawBitmap(b, null, posterBounds, brush)
    }
    restoreToCount(old)
}
