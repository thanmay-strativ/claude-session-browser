package com.mahadi.claudesessions.ui

import com.intellij.ide.BrowserUtil
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.TextAttributesKey
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileTypes.FileType
import com.intellij.openapi.fileTypes.FileTypeManager
import com.intellij.openapi.fileTypes.FileTypes
import com.intellij.openapi.fileTypes.SyntaxHighlighterFactory
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.HTMLEditorKitBuilder
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.Color
import java.awt.Dimension
import java.awt.Font
import javax.swing.JEditorPane
import javax.swing.event.HyperlinkEvent
import javax.swing.plaf.TextUI
import javax.swing.text.AbstractDocument
import javax.swing.text.BoxView
import javax.swing.text.ComponentView
import javax.swing.text.Element
import javax.swing.text.IconView
import javax.swing.text.LabelView
import javax.swing.text.ParagraphView
import javax.swing.text.SimpleAttributeSet
import javax.swing.text.StyleConstants
import javax.swing.text.StyleContext
import javax.swing.text.StyledDocument
import javax.swing.text.StyledEditorKit
import javax.swing.text.View
import javax.swing.text.ViewFactory
import kotlin.math.ceil

private val LOG = logger<CodeText>()

/**
 * A text pane that takes its width from its parent and works out its own height.
 *
 * This is the whole reason these panes are not plain `JEditorPane`s. Asked for its preferred size,
 * a text pane answers against whatever size it was last given — in a vertical stack that is the
 * wrong width, so it reports a height short of what it needs and the tail of a long message is
 * silently clipped away. Measuring the wrapped view at the parent's width is what fixes it.
 */
internal abstract class WrappedTextPane : JEditorPane() {

    protected fun configure() {
        isEditable = false
        isOpaque = false
        border = JBUI.Borders.empty()
        alignmentX = LEFT_ALIGNMENT
    }

    private var measuredWidth = -1
    private var measuredHeightAtWidth = 0

    /**
     * Pixels taken off the width when measuring, for text that must never lose its last line. Bold
     * text paints a few pixels wider than Swing measures it, so a sentence that fits a line by that
     * little is measured one line short and the last line is cut off. Measuring slightly narrower
     * can only ever leave a little spare room, never clip.
     */
    protected var measureSlack = 0

    /**
     * Sizing the root view is enough. Calling `setSize` on the pane as well — the obvious thing —
     * invalidates the parent from inside a layout query, which sets the container revalidating in
     * a loop.
     *
     * The answer is remembered for the width it was measured at. Layout asks for it several times
     * per pass, and wrapping a whole message is the expensive part of laying out a long transcript;
     * a pane whose width has not changed has nothing new to wrap.
     */
    private fun measuredHeight(width: Int): Int {
        if (width == measuredWidth) return measuredHeightAtWidth
        val root = (ui as TextUI).getRootView(this)
        root.setSize((width - measureSlack).coerceAtLeast(1).toFloat(), Int.MAX_VALUE.toFloat())
        measuredHeightAtWidth = ceil(root.getPreferredSpan(View.Y_AXIS).toDouble()).toInt()
        measuredWidth = width
        return measuredHeightAtWidth
    }

    /** New text, a new font or a new theme all change how it wraps, so the remembered height is void. */
    override fun setText(text: String?) {
        measuredWidth = -1
        super.setText(text)
    }

    override fun updateUI() {
        measuredWidth = -1
        super.updateUI()
    }

    override fun getPreferredSize(): Dimension {
        val container = parent ?: return super.getPreferredSize()
        val insets = container.insets
        val width = container.width - insets.left - insets.right
        if (width <= 0) return super.getPreferredSize()
        // Width of 1: the column stretches this to fill, and asking for the text's natural width
        // would drag the whole transcript wider than the window.
        return Dimension(1, measuredHeight(width))
    }

    override fun getMinimumSize(): Dimension = Dimension(1, preferredSize.height)

    override fun getMaximumSize(): Dimension = Dimension(Int.MAX_VALUE, preferredSize.height)
}

/** One run of prose: bold, italics, inline code, links, lists, quotes and tables, as HTML. */
internal class ProseText(html: String, measureSlackPixels: Int = 0) : WrappedTextPane() {

    init {
        measureSlack = JBUI.scale(measureSlackPixels)
        editorKit = HTMLEditorKitBuilder.simple()
        putClientProperty(HONOR_DISPLAY_PROPERTIES, true)
        configure()
        font = JBFont.label().biggerOn(1f)
        foreground = Ui.ink
        // The stylesheet travels inside the document. Adding rules to the kit's sheet instead
        // would reach every other HTML pane in the IDE — that sheet is shared.
        text = "<html><head><style>${styles()}</style></head><body>$html</body></html>"
        caretPosition = 0
        addHyperlinkListener { event ->
            if (event.eventType == HyperlinkEvent.EventType.ACTIVATED) {
                val target = event.url?.toString() ?: event.description
                if (target.startsWith("http://") || target.startsWith("https://")) BrowserUtil.browse(target)
            }
        }
    }

    private fun styles(): String = """
        body { margin: 0; }
        p { margin: 0 0 10 0; }
        ol, ul { margin: 2 0 10 20; }
        li { margin: 0 0 5 0; }
        blockquote { margin: 2 0 10 12; }
        table { margin: 3 0 10 0; }
        code { font-family: monospace; }
        a { color: #${ColorUtil.toHex(Ui.ACCENT)}; }
    """.trimIndent()
}

/**
 * A fenced block's code, coloured by the IDE's own lexer for whatever language the fence named.
 *
 * The colours come from the active editor scheme, so a code block in a transcript matches the
 * same code in an editor tab, in either theme, without this file knowing a single hex value.
 * Anything the IDE has no lexer for — no language on the fence, or one this install has no
 * support for — simply stays in plain ink rather than guessing.
 */
internal class CodeText(
    language: String?,
    code: String,
    monospace: Boolean = true,
    muted: Boolean = false,
) : WrappedTextPane() {

    init {
        editorKit = WrapEditorKit()
        configure()
        font = if (monospace) JBFont.create(Font(Font.MONOSPACED, Font.PLAIN, JBUI.scaleFontSize(12f))) else UIUtil.getLabelFont()
        foreground = if (muted) Ui.inkMuted else Ui.ink
        text = code
        caretPosition = 0
        applyForegroundToText()
        highlight(language, code)
    }

    /**
     * A styled document paints any run that has no colour of its own in black, whatever the pane's
     * foreground says. Black on white goes unnoticed in the light theme and is close to invisible
     * in the dark one, so the pane's colour is given to the document's default style, which every
     * run without its own colour falls back to. Highlighted tokens keep theirs.
     */
    private fun applyForegroundToText() {
        val defaultStyle = (document as? StyledDocument)?.getStyle(StyleContext.DEFAULT_STYLE) ?: return
        StyleConstants.setForeground(defaultStyle, foreground)
    }

    private fun highlight(language: String?, code: String) {
        val document = document as? StyledDocument ?: return
        val fileType = fileTypeFor(language) ?: return
        val highlighter = SyntaxHighlighterFactory.getSyntaxHighlighter(fileType, null, null) ?: return
        val scheme = EditorColorsManager.getInstance().globalScheme
        try {
            val lexer = highlighter.highlightingLexer
            lexer.start(code)
            while (true) {
                val tokenType = lexer.tokenType ?: break
                // Later keys win: a highlighter lists them from most general to most specific.
                val keys: Array<out TextAttributesKey> = highlighter.getTokenHighlights(tokenType)
                val attributes: TextAttributes? =
                    keys.reversed().firstNotNullOfOrNull { key -> scheme.getAttributes(key) }
                val foreground: Color? = attributes?.foregroundColor
                if (attributes != null && foreground != null) {
                    val fontType: Int = attributes.fontType
                    val style = SimpleAttributeSet()
                    StyleConstants.setForeground(style, foreground)
                    StyleConstants.setBold(style, fontType and Font.BOLD != 0)
                    StyleConstants.setItalic(style, fontType and Font.ITALIC != 0)
                    document.setCharacterAttributes(
                        lexer.tokenStart,
                        lexer.tokenEnd - lexer.tokenStart,
                        style,
                        false,
                    )
                }
                lexer.advance()
            }
        } catch (throwable: Throwable) {
            // A third-party lexer throwing must not cost us the transcript; plain code will do.
            LOG.debug("Highlighting a $language block failed", throwable)
        }
    }

    /**
     * Fence tags are what people type, not file extensions, so the common ones are mapped by hand
     * and anything else is tried as an extension on the chance that it is one (`sql`, `toml`).
     */
    private fun fileTypeFor(language: String?): FileType? {
        val tag = language?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
        val extension = when (tag) {
            "bash", "sh", "shell", "zsh", "console", "terminal" -> "sh"
            "python", "py", "python3" -> "py"
            "kotlin" -> "kt"
            "javascript", "node" -> "js"
            "typescript" -> "ts"
            "yml" -> "yaml"
            "markdown" -> "md"
            "patch" -> "diff"
            "dockerfile" -> "dockerfile"
            "text", "txt", "plain", "output", "log" -> return null
            else -> tag
        }
        val fileType = FileTypeManager.getInstance().getFileTypeByExtension(extension)
        return fileType.takeIf { it != FileTypes.UNKNOWN && it != FileTypes.PLAIN_TEXT }
    }
}

/**
 * Long lines wrap instead of running off the edge.
 *
 * A styled pane refuses to break inside a "word", and a shell command is one long word — so
 * without this the tail of a command is unreachable, the transcript having no horizontal
 * scrollbar. Reporting no minimum width for a text run is what permits the break.
 */
private class WrapEditorKit : StyledEditorKit() {

    private val wrappingFactory = ViewFactory { element ->
        when (element.name) {
            AbstractDocument.ContentElementName -> WrapLabelView(element)
            AbstractDocument.ParagraphElementName -> ParagraphView(element)
            AbstractDocument.SectionElementName -> BoxView(element, View.Y_AXIS)
            StyleConstants.ComponentElementName -> ComponentView(element)
            StyleConstants.IconElementName -> IconView(element)
            else -> LabelView(element)
        }
    }

    override fun getViewFactory(): ViewFactory = wrappingFactory

    private class WrapLabelView(element: Element) : LabelView(element) {
        override fun getMinimumSpan(axis: Int): Float =
            if (axis == X_AXIS) 0f else super.getMinimumSpan(axis)
    }
}
