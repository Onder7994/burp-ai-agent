package com.ondersec.burpai.ui

import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.node.Code
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.HtmlBlock
import org.commonmark.node.HtmlInline
import org.commonmark.node.Image
import org.commonmark.node.IndentedCodeBlock
import org.commonmark.node.Link
import org.commonmark.node.Node
import org.commonmark.node.Text
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Font
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import javax.swing.BorderFactory
import javax.swing.BoxLayout
import javax.swing.JButton
import javax.swing.JEditorPane
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.SwingUtilities
import javax.swing.UIManager
import javax.swing.text.html.HTMLEditorKit

/**
 * Safe Markdown: raw HTML is escaped, images become their alt text, links become plain text with
 * the URL shown (never opened or fetched). Code blocks are separate components with a Copy button.
 */
object SafeMarkdown {
    private val extensions = listOf(TablesExtension.create())
    private val parser: Parser = Parser.builder().extensions(extensions).build()
    private val renderer: HtmlRenderer = HtmlRenderer.builder().extensions(extensions).escapeHtml(true).sanitizeUrls(true).build()

    sealed interface Segment {
        data class Html(val html: String) : Segment
        data class CodeBlock(val code: String, val info: String) : Segment
    }

    fun segments(markdown: String): List<Segment> {
        val doc = parser.parse(markdown)
        neutralize(doc)
        val out = mutableListOf<Segment>()
        val pending = StringBuilder()
        fun flush() { if (pending.isNotBlank()) out += Segment.Html(pending.toString()); pending.setLength(0) }
        var child = doc.firstChild
        while (child != null) {
            val next = child.next
            when (child) {
                is FencedCodeBlock -> { flush(); out += Segment.CodeBlock(child.literal.trimEnd('\n'), child.info ?: "") }
                is IndentedCodeBlock -> { flush(); out += Segment.CodeBlock(child.literal.trimEnd('\n'), "") }
                else -> pending.append(renderer.render(child))
            }
            child = next
        }
        flush()
        return out
    }

    /** Replaces images, links and raw HTML nodes with inert text. */
    private fun neutralize(root: Node) {
        val replace = mutableListOf<Node>()
        fun walk(n: Node) {
            var c = n.firstChild
            while (c != null) {
                if (c is Image || c is Link || c is HtmlInline || c is HtmlBlock) replace += c else walk(c)
                c = c.next
            }
        }
        walk(root)
        for (n in replace) {
            val text = when (n) {
                is Image -> "[image: ${plain(n)}] (${n.destination})"
                is Link -> plain(n).let { t -> if (t == n.destination) t else "$t (${n.destination})" }
                is HtmlInline -> n.literal
                is HtmlBlock -> n.literal
                else -> ""
            }
            val node = if (n is Link || n is Image) Code(text) else Text(text)
            n.insertBefore(node)
            n.unlink()
        }
    }

    private fun plain(n: Node): String {
        val sb = StringBuilder()
        fun walk(x: Node) {
            var c = x.firstChild
            while (c != null) { if (c is Text) sb.append(c.literal) else if (c is Code) sb.append(c.literal) else walk(c); c = c.next }
        }
        walk(n)
        return sb.toString()
    }
}

/** HTML pane that wraps to its parent's width and never loads remote resources. */
class WrappingHtmlPane : JEditorPane() {
    init {
        isEditable = false
        isOpaque = false
        putClientProperty(HONOR_DISPLAY_PROPERTIES, true)
        val kit = HTMLEditorKit()
        editorKit = kit
        val font = UIManager.getFont("Label.font") ?: Font(Font.SANS_SERIF, Font.PLAIN, 13)
        val mono = Font(Font.MONOSPACED, Font.PLAIN, font.size)
        kit.styleSheet.addRule("body { font-family: '${font.family}'; font-size: ${font.size}pt; margin: 0; }")
        kit.styleSheet.addRule("code { font-family: '${mono.family}'; }")
        kit.styleSheet.addRule("table { border-collapse: collapse; } td, th { border: 1px solid #888888; padding: 2px 6px; }")
        font.let { this.font = it }
    }

    override fun getPreferredSize(): Dimension {
        val w = parent?.width ?: 0
        if (w > 0) setSize(w, Short.MAX_VALUE.toInt())
        return super.getPreferredSize()
    }

    // Wrapped height depends on width; ancestors (BoxLayout) cache sizes, so re-layout when the width changes
    // (scrollbar appears, column resized) or the last lines are clipped. Deferred: an invalidation made
    // during the current layout pass is discarded when that pass marks the tree valid.
    override fun setBounds(x: Int, y: Int, width: Int, height: Int) {
        val widthChanged = width != this.width
        super.setBounds(x, y, width, height)
        if (widthChanged && width > 0) SwingUtilities.invokeLater { revalidate() }
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

class CodeBlockView(code: String, info: String) : JPanel(BorderLayout()) {
    init {
        isOpaque = false
        border = BorderFactory.createCompoundBorder(BorderFactory.createEmptyBorder(4, 0, 4, 0), BorderFactory.createLineBorder(UIManager.getColor("Separator.foreground") ?: java.awt.Color.GRAY))
        val area = JTextArea(code).apply {
            isEditable = false
            font = Font(Font.MONOSPACED, Font.PLAIN, (UIManager.getFont("Label.font")?.size ?: 13))
            lineWrap = false
            border = BorderFactory.createEmptyBorder(4, 6, 4, 6)
        }
        val scroll = javax.swing.JScrollPane(area, javax.swing.ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER, javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED)
        scroll.border = null
        val bar = JPanel(FlowLayout(FlowLayout.RIGHT, 4, 0)).apply { isOpaque = false }
        if (info.isNotBlank()) bar.add(javax.swing.JLabel(info.take(30)))
        bar.add(JButton("Copy").apply {
            toolTipText = "Copy this code block"
            addActionListener { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(code), null) }
        })
        add(bar, BorderLayout.NORTH)
        add(scroll, BorderLayout.CENTER)
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

/** A rendered Markdown document made of HTML and code-block segments. */
class MarkdownView : JPanel() {
    private var last: String? = null

    init {
        layout = BoxLayout(this, BoxLayout.Y_AXIS)
        isOpaque = false
    }

    fun setMarkdown(md: String) {
        if (md == last) return
        last = md
        removeAll()
        for (seg in SafeMarkdown.segments(md)) {
            val c = when (seg) {
                is SafeMarkdown.Segment.Html -> WrappingHtmlPane().apply { text = "<html><body>${seg.html}</body></html>" }
                is SafeMarkdown.Segment.CodeBlock -> CodeBlockView(seg.code, seg.info)
            }
            c.alignmentX = LEFT_ALIGNMENT
            add(c)
        }
        revalidate()
        repaint()
    }

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}
