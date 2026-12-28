package io.github.hsd221.phonebridge.ui

import android.annotation.SuppressLint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.BackgroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.QuoteSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.view.OneShotPreDrawListener
import io.github.hsd221.phonebridge.AppRelease
import io.github.hsd221.phonebridge.R
import org.commonmark.node.BlockQuote
import org.commonmark.node.Code
import org.commonmark.node.Emphasis
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HardLineBreak
import org.commonmark.node.Heading
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.ListItem
import org.commonmark.node.Node
import org.commonmark.node.OrderedList
import org.commonmark.node.Paragraph
import org.commonmark.node.SoftLineBreak
import org.commonmark.node.StrongEmphasis
import org.commonmark.node.Text
import org.commonmark.node.ThematicBreak

/** 弹窗和展开状态共用完整的富文本，设置页默认预览四行。 */
@SuppressLint("ViewConstructor")
internal class UpdateNotes(private val ui: BridgeUi) : LinearLayout(ui.context) {
    private companion object { const val PREVIEW_LINES = 4 }

    init { orientation = VERTICAL }

    private val notes = ui.note(this, "", ui.ink).apply { id = R.id.update_notes }
    private val toggle = ui.addButton(this, "", ButtonKind.QUIET, R.id.toggle_update_notes) {
        expanded = !expanded
        if (!expanded) OneShotPreDrawListener.add(this, ::revealPreview)
    }
    var text: CharSequence = ""; private set
    private var preview: CharSequence = ""
    var expanded = false
        set(value) {
            field = value
            notes.maxLines = if (value) Int.MAX_VALUE else PREVIEW_LINES
            notes.ellipsize = if (value) null else TextUtils.TruncateAt.END
            notes.text = if (value) text else preview
            toggle.setText(if (value) R.string.collapse_update_notes else R.string.expand_update_notes)
        }

    private fun revealPreview() {
        // 页面底部为浮动导航留有内边距。横屏大字号放不下整个预览时优先露出按钮。
        val page = generateSequence(parent) { it.parent }.filterIsInstance<ScrollView>().firstOrNull() ?: return
        val available = page.height - page.paddingTop - page.paddingBottom
        val top = (height - available).coerceIn(0, toggle.top)
        requestRectangleOnScreen(Rect(0, top, width, height + page.paddingBottom), true)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        if (notes.visibility == GONE) return
        val layout = notes.layout ?: return
        val last = layout.lineCount - 1
        val overflows = layout.lineCount > PREVIEW_LINES || last >= 0 &&
            (layout.getEllipsisCount(last) > 0 || layout.getLineEnd(last) < text.length)
        val target = if (overflows) VISIBLE else GONE
        // 在布局前就为按钮分配空间，避免首次展示或旋转时出现零高按钮。
        if (toggle.visibility != target) {
            toggle.visibility = target
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    fun bind(release: AppRelease?) {
        val language = resources.configuration.locales[0].language
        val blocks = release?.notesFor(language).orEmpty()
        text = if (blocks.isEmpty()) "" else NotesRenderer(ui).render(blocks)
        // TextView 计算末行省略号时不扣除列表缩进。预览保留项目符号与行内样式。
        preview = SpannableString(text).apply {
            getSpans(0, length, LeadingMarginSpan::class.java).forEach { removeSpan(it) }
        }
        notes.visibility = if (text.isBlank()) GONE else VISIBLE
        toggle.visibility = GONE
        expanded = false
    }

    fun promptBody(onSkip: () -> Unit): LinearLayout {
        val body = ui.column()
        val scroll = object : ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val limit = ui.dp(resources.configuration.screenHeightDp * 55 / 100)
                val height = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) limit
                    else minOf(MeasureSpec.getSize(heightMeasureSpec), limit)
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.AT_MOST))
            }
        }
        scroll.addView(ui.text("", 16f).apply {
            id = R.id.update_prompt_notes
            text = this@UpdateNotes.text.ifBlank { context.getString(R.string.new_version_published) }
            setPadding(ui.dp(24), ui.dp(12), ui.dp(24), ui.dp(12))
        })
        body.addView(scroll, LayoutParams(-1, -2, 1f))
        ui.divider(body)
        ui.addButton(body, context.getString(R.string.skip_version), ButtonKind.QUIET, R.id.update_prompt_skip, onSkip).apply {
            setTextColor(ui.secondary)
            typeface = Typeface.DEFAULT
        }
        return body
    }
}

/** 只生成原生文字样式。链接和图片保留说明文字，不加载外部资源或执行 HTML。 */
private class NotesRenderer(private val ui: BridgeUi) {
    private val out = SpannableStringBuilder()

    fun render(blocks: List<Node>): Spanned {
        append(blocks.asSequence(), 0)
        return out
    }

    private fun children(parent: Node, depth: Int) {
        append(generateSequence(parent.firstChild) { it.next }, depth)
    }

    private fun append(nodes: Sequence<Node>, depth: Int) {
        var item = 0
        for (node in nodes) {
            when (node) {
                is Text -> out.append(node.literal)
                is SoftLineBreak -> out.append(' ')
                is HardLineBreak -> out.append('\n')
                is Paragraph -> {
                    if (node.parent !is ListItem || node.previous != null) line()
                    children(node, depth)
                }
                is Heading -> {
                    line(blank = true)
                    val start = out.length
                    children(node, depth)
                    span(start, RelativeSizeSpan(if (node.level <= 2) 1.25f else 1.12f))
                    span(start, StyleSpan(Typeface.BOLD))
                }
                is ListItem -> {
                    line()
                    val start = out.length
                    val ordered = node.parent as? OrderedList
                    out.append(if (ordered != null) "${(ordered.markerStartNumber ?: 1) + item++}. " else "•  ")
                    children(node, depth + 1)
                    val indent = ui.dp(depth * 16)
                    // 嵌套列表各自缩进，父项的悬挂缩进只覆盖自身段落。
                    val end = out.indexOf('\n', start).takeIf { it >= 0 } ?: out.length
                    span(start, LeadingMarginSpan.Standard(indent, indent + ui.dp(if (ordered != null) 22 else 14)), end)
                }
                is Emphasis, is StrongEmphasis -> {
                    val start = out.length
                    children(node, depth)
                    span(start, StyleSpan(if (node is Emphasis) Typeface.ITALIC else Typeface.BOLD))
                }
                is Code -> code(node.literal)
                is FencedCodeBlock -> { line(); code(node.literal.trimEnd('\n')) }
                is IndentedCodeBlock -> { line(); code(node.literal.trimEnd('\n')) }
                is BlockQuote -> {
                    line()
                    val start = out.length
                    children(node, depth)
                    span(start, QuoteSpan(ui.accent, ui.dp(3), ui.dp(8)))
                }
                is ThematicBreak -> { line(); out.append("——") }
                else -> children(node, depth)
            }
        }
    }

    private fun line(blank: Boolean = false) {
        if (out.isNotEmpty() && out.last() != '\n') out.append(if (blank) "\n\n" else "\n")
    }

    private fun code(value: String) {
        val start = out.length
        out.append(value)
        span(start, TypefaceSpan("monospace"))
        span(start, BackgroundColorSpan(ui.mutedSurface))
    }

    private fun span(start: Int, style: Any, end: Int = out.length) {
        if (start < end) out.setSpan(style, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }
}
