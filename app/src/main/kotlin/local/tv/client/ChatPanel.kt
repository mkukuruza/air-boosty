package local.tv.client

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/** A view over the existing SurfaceView. Opening the panel never changes the decoder or video URL. */
internal class ChatPanel(
    context: Context, private val target: ChatTarget, private val api: ChatApi,
    initialDraft: String, private val dismiss: () -> Unit
) : LinearLayout(context) {
    private val padding = context.dp(12)
    private val heading = TextView(context)
    private val status = TextView(context)
    private val rows = Lines()
    private val list = ListView(context)
    private val write = Button(context)
    private var dialog: AlertDialog? = null
    private var session: ChatSession? = null
    private var writable = false
    private var pending = false
    private var draft = initialDraft
    val unsentText get() = if (pending) "" else draft
    private var version = 0
    private val closeButton = Button(context)
    private val latest = Button(context)
    val count get() = rows.count

    init {
        orientation = VERTICAL
        setBackgroundColor(0xe5101419.toInt())
        isClickable = true
        setPadding(padding, padding, padding, padding)
        val top = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        heading.apply { text = "Чат эфира"; textSize = 18f; setTextColor(Color.WHITE) }
        top.addView(heading, LayoutParams(0, -2, 1f))
        closeButton.apply {
            text = "×"
            textSize = 23f
            contentDescription = "Скрыть чат"
            setPadding(0,0,0,0)
            setOnClickListener { dismiss() }
        }
        latest.apply {
            text = "Вниз ↓"
            contentDescription = "К новым сообщениям"
            textSize = 14f
            isAllCaps = false
            visibility = GONE
            minWidth = 0
            setPadding(context.dp(6),0,context.dp(6),0)
            setOnClickListener { toLatest() }
        }
        top.addView(latest, LayoutParams(context.dp(70),context.dp(44)).apply { marginEnd = context.dp(6) })
        top.addView(closeButton, LayoutParams(context.dp(46),context.dp(44)))
        addView(top, LayoutParams(-1, -2))
        status.apply {
            textSize = 13f
            setTextColor(0xffe4c2ac.toInt())
            setPadding(0,0,0,padding)
            text = ChatStatus.Connecting.label
        }
        addView(status, LayoutParams(-1, -2))
        list.apply {
            divider = null
            isStackFromBottom = true
            transcriptMode = AbsListView.TRANSCRIPT_MODE_NORMAL
            adapter = rows
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView, state: Int) = Unit
                override fun onScroll(view: AbsListView, first: Int, visible: Int, total: Int) {
                    val away = visible > 0 && first + visible < total
                    latest.visibility = if (away) VISIBLE else GONE
                }
            })
            setOnItemClickListener { _, _, _, _ -> if (write.isEnabled) write.requestFocus() }
        }
        addView(list, LayoutParams(-1,0,1f))
        write.apply {
            text = "Написать"
            textSize = 15f
            isAllCaps = false
            isEnabled = false
            setOnClickListener { compose() }
        }
        addView(write, LayoutParams(-1, -2))
        for (button in listOf(closeButton, latest, write)) {
            fun style(focused: Boolean) {
                button.setTextColor(if (focused) 0xff101419.toInt() else Color.WHITE)
                button.background = GradientDrawable().apply {
                    cornerRadius = context.dp(8).toFloat()
                    setColor(if (focused) 0xffff9865.toInt() else 0xff303e4c.toInt())
                }
            }
            button.setOnFocusChangeListener { _, focused -> style(focused) }
            style(false)
        }
        updateButton()
    }

    private fun updateButton() {
        write.isEnabled = writable && !pending
        write.alpha = if (write.isEnabled) 1f else .55f
        val label = when {
            pending -> "Отправляем…"
            draft.isNotEmpty() -> "Продолжить ввод"
            else -> "Написать"
        }
        if (write.text != label) write.text = label
    }

    private fun compose() {
        if (dialog != null || !write.isEnabled) return
        val input = EditText(context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            isSaveEnabled = false
            filters = arrayOf(InputFilter.LengthFilter(CHAT_LIMIT))
            setText(draft)
            setSelection(length())
            hint = "Текст увидят участники чата · до $CHAT_LIMIT символов"
        }
        val box = AlertDialog.Builder(context).setTitle("Сообщение в чат")
            .setView(input).setNegativeButton("Отмена", null)
            .setPositiveButton("Отправить", null).create()
        dialog = box
        box.setOnDismissListener { input.text.clear(); dialog = null }
        box.show()
        box.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = input.text.toString().trim()
            if (text.isEmpty()) { input.error = "Введите сообщение"; return@setOnClickListener }
            if (session?.send(text) == true) {
                draft = text
                pending = true
                updateButton()
                box.dismiss()
            } else input.error = "Чат пока недоступен"
        }
        input.requestFocus()
    }

    fun toLatest() {
        if (rows.count > 0) list.setSelection(rows.count - 1)
        focusChat()
    }

    fun focusChat() {
        val target = when {
            write.isEnabled -> write
            rows.count > 0 -> list
            else -> closeButton
        }
        // The first hardware key can arrive while a touchscreen device is still in touch mode.
        target.requestFocusFromTouch()
        if (target === list) list.setSelection(rows.count - 1)
    }

    fun start() {
        if (session != null) return
        val expected = ++version
        session = ChatSession(target, api, render = { snapshot ->
            post { if (version == expected) render(snapshot) }
        }, sent = { result ->
            post {
                if (version == expected) {
                    pending = false
                    if (result == ChatSendResult.Sent) draft = ""
                    if (result.hint.isNotEmpty()) context.toast(result.hint)
                    updateButton()
                }
            }
        }).also { it.start() }
    }

    private fun render(snapshot: ChatSnapshot) {
        writable = snapshot.canWrite
        dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = writable
        if (snapshot.status == ChatStatus.Denied || snapshot.status == ChatStatus.Finished) {
            dialog?.dismiss()
            pending = false
            draft = ""
        }
        updateButton()
        val label = if (snapshot.lines.isEmpty() &&
            (snapshot.status == ChatStatus.Online || snapshot.status == ChatStatus.Polling))
            "Сообщений пока нет" else snapshot.status.label
        if (status.text != label) status.text = label
        val anchor = if (list.hasFocus()) rows.items.getOrNull(list.selectedItemPosition)?.id else null
        val previous = list.firstVisiblePosition
        val top = list.getChildAt(0)?.top ?: 0
        val atBottom = !list.canScrollVertically(1)
        rows.items = snapshot.lines
        rows.notifyDataSetChanged()
        if (anchor != null) {
            val index = snapshot.lines.indexOfFirst { it.id == anchor }
            if (index >= 0) list.setSelection(index)
        } else if (atBottom && rows.count > 0) list.setSelection(rows.count - 1)
        else if (!atBottom) list.setSelectionFromTop(previous,top)
    }

    fun stop() {
        version++
        dialog?.dismiss()
        session?.close()
        session = null
        pending = false
        writable = false
        draft = ""
        rows.items = emptyList()
        rows.notifyDataSetChanged()
        status.text = ChatStatus.Connecting.label
        updateButton()
    }

    private inner class Lines : BaseAdapter() {
        var items = emptyList<ChatLine>()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, recycled: View?, parent: ViewGroup): View {
            val entry = getItem(position)
            val view = recycled as? TextView ?: TextView(context).apply {
                textSize = 15f
                setTextColor(Color.WHITE)
                setPadding(0, context.dp(6), 0, context.dp(6))
            }
            if (view.tag === entry) return view
            view.tag = entry
            view.text = SpannableStringBuilder(entry.author).apply {
                if (entry.badge.isNotEmpty()) append(" · ").append(entry.badge)
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(0xffffac84.toInt()), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append("  ").append(entry.text)
            }
            return view
        }
    }
}
