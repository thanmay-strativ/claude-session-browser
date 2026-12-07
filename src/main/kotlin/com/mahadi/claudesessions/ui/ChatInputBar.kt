package com.mahadi.claudesessions.ui

import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColorUtil
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.AsyncProcessIcon
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.mahadi.claudesessions.ChatOptions
import com.mahadi.claudesessions.SessionSettings
import com.mahadi.claudesessions.TranscriptMeta
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.JComponent
import javax.swing.ScrollPaneConstants
import javax.swing.Timer
import javax.swing.event.DocumentEvent
import javax.swing.plaf.TextUI
import javax.swing.text.View
import kotlin.math.ceil

private const val MAX_VISIBLE_LINES = 10
private const val GROW_MILLIS = 120
private const val PRESS_MILLIS = 100
private const val SEND_DIAMETER = 28

private val MODELS: List<Pair<String?, String>> = listOf(
    null to "Session default",
    "opus" to "Opus",
    "sonnet" to "Sonnet",
    "haiku" to "Haiku",
)

private val EFFORTS: List<Pair<String?, String>> = listOf(
    null to "Session default",
    "low" to "Low",
    "medium" to "Medium",
    "high" to "High",
    "xhigh" to "Extra high",
    "max" to "Max",
)

/** `bypassPermissions` is left out on purpose: switching every safety check off is not a thing to do from a dropdown. */
private val MODES: List<Pair<String?, String>> = listOf(
    null to "Session default",
    "manual" to "Ask first",
    "acceptEdits" to "Accept edits",
    "plan" to "Plan",
    "auto" to "Auto",
    "dontAsk" to "Don't ask",
)

/**
 * Where you talk to Claude: a text box that grows with what you type, and under it what the next
 * message will run with, in the order a person checks it.
 *
 * Enter sends and Shift+Enter starts a new line, because that is what the terminal does and what
 * most chat boxes do. While Claude is working the box stays usable: a message sent then waits its
 * turn, and Esc stops the one in progress.
 */
internal class ChatInputBar(private val listener: Listener) : JBPanel<ChatInputBar>(BorderLayout()) {

    interface Listener {
        fun onSend(text: String)

        fun onStop()

        fun onOverrideBlock()
    }

    private var modelChoice: String? = SessionSettings.chatOption("model")
    private var effortChoice: String? = SessionSettings.chatOption("effort")
    private var modeChoice: String? = SessionSettings.chatOption("mode")
    private var meta = TranscriptMeta()

    val options: ChatOptions get() = ChatOptions(modelChoice, effortChoice, modeChoice)

    private var running = false
    private var blockedReason: String? = null
    private var history: List<String> = emptyList()
    private var historyIndex = -1
    private var draftBeforeHistory = ""

    private val textArea = JBTextArea(1, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        border = JBUI.Borders.empty(9, 12, 9, 4)
        emptyText.text = "Ask Claude to continue…"
    }

    private val scrollPane = JBScrollPane(textArea).apply {
        border = JBUI.Borders.empty()
        viewportBorder = JBUI.Borders.empty()
        isOpaque = false
        viewport.isOpaque = false
        horizontalScrollBarPolicy = ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        verticalScrollBarPolicy = ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
    }

    private val sendButton = SendButton { submit() }

    private val modelChip = DropdownChip("Model") { anchor -> choose(anchor, "Model", MODELS, modelChoice) { modelChoice = it; saved("model", it) } }
    private val effortChip = DropdownChip("Effort") { anchor -> choose(anchor, "Effort", EFFORTS, effortChoice) { effortChoice = it; saved("effort", it) } }
    private val modeChip = DropdownChip("Mode") { anchor -> choose(anchor, "Permission mode", MODES, modeChoice) { modeChoice = it; saved("mode", it) } }
    private val contextLabel = smallLabel().apply { border = JBUI.Borders.emptyLeft(6) }
    private val branchLabel = smallLabel().apply { border = JBUI.Borders.emptyLeft(6) }
    private val hintLabel = smallLabel("Enter to send  ·  Shift+Enter for a new line").apply { border = JBUI.Borders.emptyLeft(10) }

    private val spinner = AsyncProcessIcon("Claude is working").apply { isVisible = false }
    private val statusLabel = smallLabel()
    private val overrideChip = ActionChip("Reply anyway") { listener.onOverrideBlock() }.apply { isVisible = false }

    private var growTween: Timer? = null
    private var shownHeight = 0

    init {
        border = JBUI.Borders.compound(
            JBUI.Borders.customLine(Ui.CARD_BORDER, 1, 0, 0, 0),
            JBUI.Borders.empty(10, 18, 10, 18),
        )

        val surface = InputSurface(textArea).apply {
            add(scrollPane, BorderLayout.CENTER)
            add(
                JBPanel<JBPanel<*>>(BorderLayout()).apply {
                    isOpaque = false
                    border = JBUI.Borders.empty(0, 0, 6, 6)
                    add(sendButton, BorderLayout.SOUTH)
                },
                BorderLayout.EAST,
            )
        }

        val chips = JBPanel<JBPanel<*>>(OverflowRowLayout(JBUI.scale(6))).apply {
            isOpaque = false
            add(modelChip)
            add(effortChip)
            add(modeChip)
            add(contextLabel)
            add(branchLabel)
            add(hintLabel)
        }
        val status = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(overrideChip)
            add(spinner)
            add(statusLabel)
        }
        val footer = JBPanel<JBPanel<*>>(BorderLayout(JBUI.scale(8), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(7)
            add(chips, BorderLayout.CENTER)
            add(status, BorderLayout.EAST)
        }

        add(surface, BorderLayout.CENTER)
        add(footer, BorderLayout.SOUTH)

        installKeys()
        textArea.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) {
                updateHeight(animate = true)
                updateSendLook()
            }
        })
        scrollPane.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = updateHeight(animate = false)
        })
        refreshChips()
        updateSendLook()
        shownHeight = minimumHeight()
        scrollPane.preferredSize = Dimension(1, shownHeight)
    }

    val inputComponent: JComponent get() = textArea

    fun setMeta(newMeta: TranscriptMeta, branch: String?) {
        meta = newMeta
        contextLabel.text = newMeta.contextTokens?.let { "ctx ${Ui.formatCompact(it)}" }.orEmpty()
        contextLabel.toolTipText = newMeta.contextTokens?.let { "%,d tokens in the conversation so far".format(it) }
        contextLabel.isVisible = newMeta.contextTokens != null
        branchLabel.text = branch.orEmpty()
        branchLabel.isVisible = !branch.isNullOrBlank() && branch != "HEAD"
        refreshChips()
    }

    /** Earlier prompts, oldest first, for the Up arrow to walk back through. */
    fun setHistory(prompts: List<String>) {
        history = prompts
    }

    fun setRunning(isRunning: Boolean, statusText: String?) {
        running = isRunning
        spinner.isVisible = isRunning
        if (isRunning) spinner.resume() else spinner.suspend()
        statusLabel.text = statusText.orEmpty()
        updateSendLook()
    }

    /** Disables typing and says why, for a session another window is already driving. */
    fun setBlocked(reason: String?) {
        blockedReason = reason
        textArea.isEditable = reason == null
        textArea.emptyText.text = reason ?: "Ask Claude to continue…"
        textArea.toolTipText = reason
        overrideChip.isVisible = reason != null
        updateSendLook()
        textArea.repaint()
    }

    fun focusInput() {
        textArea.requestFocusInWindow()
    }

    private fun smallLabel(text: String = ""): JBLabel = JBLabel(text).apply {
        font = JBFont.small()
        foreground = Ui.inkMuted
    }

    private fun saved(name: String, value: String?) {
        SessionSettings.setChatOption(name, value)
        refreshChips()
    }

    private fun refreshChips() {
        modelChip.setLabel(MODELS.labelOf(modelChoice) ?: modelNameOf(meta.model) ?: "Model")
        effortChip.setLabel(EFFORTS.labelOf(effortChoice) ?: EFFORTS.labelOf(meta.effort) ?: "Effort")
        modeChip.setLabel(MODES.labelOf(modeChoice) ?: MODES.labelOf(meta.permissionMode) ?: "Mode")
        (modelChip.parent as? JComponent)?.revalidate()
    }

    private fun List<Pair<String?, String>>.labelOf(value: String?): String? =
        value?.let { wanted -> firstOrNull { it.first == wanted }?.second }

    private fun modelNameOf(raw: String?): String? = when {
        raw == null -> null
        raw.contains("opus") -> "Opus"
        raw.contains("sonnet") -> "Sonnet"
        raw.contains("haiku") -> "Haiku"
        raw.contains("fable") -> "Fable"
        else -> raw
    }

    private fun choose(
        anchor: JComponent,
        title: String,
        choices: List<Pair<String?, String>>,
        current: String?,
        onChosen: (String?) -> Unit,
    ) {
        JBPopupFactory.getInstance()
            .createPopupChooserBuilder(choices.map { it.second })
            .setTitle(title)
            .setSelectedValue(choices.labelOf(current) ?: choices.first().second, true)
            .setItemChosenCallback { label -> onChosen(choices.first { it.second == label }.first) }
            .createPopup()
            .show(RelativePoint.getNorthWestOf(anchor))
    }

    private fun installKeys() {
        textArea.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(event: KeyEvent) {
                when {
                    event.keyCode == KeyEvent.VK_ENTER && event.isShiftDown -> {
                        textArea.replaceSelection("\n")
                        event.consume()
                    }

                    event.keyCode == KeyEvent.VK_ENTER && !event.isAltDown && !event.isMetaDown -> {
                        submit()
                        event.consume()
                    }

                    event.keyCode == KeyEvent.VK_ESCAPE && running -> {
                        listener.onStop()
                        event.consume()
                    }

                    event.keyCode == KeyEvent.VK_UP && caretOnFirstLine() && showEarlierPrompt() -> event.consume()
                    event.keyCode == KeyEvent.VK_DOWN && caretOnLastLine() && showLaterPrompt() -> event.consume()
                }
            }
        })
        textArea.addFocusListener(object : FocusAdapter() {
            override fun focusGained(event: FocusEvent) {
                parent?.repaint()
            }

            override fun focusLost(event: FocusEvent) {
                parent?.repaint()
            }
        })
    }

    private fun caretOnFirstLine(): Boolean = textArea.getLineOfOffset(textArea.caretPosition) == 0

    private fun caretOnLastLine(): Boolean =
        textArea.getLineOfOffset(textArea.caretPosition) == textArea.lineCount - 1

    private fun showEarlierPrompt(): Boolean {
        if (history.isEmpty() || historyIndex >= history.size - 1) return false
        if (historyIndex == -1) draftBeforeHistory = textArea.text
        historyIndex++
        textArea.text = history[history.size - 1 - historyIndex]
        return true
    }

    private fun showLaterPrompt(): Boolean {
        if (historyIndex < 0) return false
        historyIndex--
        textArea.text = if (historyIndex < 0) draftBeforeHistory else history[history.size - 1 - historyIndex]
        return true
    }

    private fun submit() {
        val text = textArea.text.trim()
        when {
            blockedReason != null -> return
            text.isEmpty() && running -> listener.onStop()
            text.isEmpty() -> return
            else -> {
                historyIndex = -1
                textArea.text = ""
                listener.onSend(text)
            }
        }
    }

    private fun updateSendLook() {
        sendButton.look = when {
            blockedReason != null -> SendLook.DISABLED
            textArea.text.isNotBlank() -> SendLook.SEND
            running -> SendLook.STOP
            else -> SendLook.DISABLED
        }
    }

    private fun lineHeight(): Int = textArea.getFontMetrics(textArea.font).height

    private fun minimumHeight(): Int = lineHeight() + textArea.insets.top + textArea.insets.bottom

    private fun maximumHeight(): Int = lineHeight() * MAX_VISIBLE_LINES + textArea.insets.top + textArea.insets.bottom

    /** Wrapped text height at the box's current width, which `JTextArea` will not report until it has been laid out. */
    private fun contentHeight(): Int {
        val insets = textArea.insets
        val width = scrollPane.viewport.width - insets.left - insets.right
        if (width <= 0) return minimumHeight()
        val root = (textArea.ui as TextUI).getRootView(textArea)
        root.setSize(width.toFloat(), Int.MAX_VALUE.toFloat())
        return ceil(root.getPreferredSpan(View.Y_AXIS).toDouble()).toInt() + insets.top + insets.bottom
    }

    private fun updateHeight(animate: Boolean) {
        val target = contentHeight().coerceIn(minimumHeight(), maximumHeight())
        scrollPane.verticalScrollBarPolicy = if (contentHeight() > maximumHeight()) {
            ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED
        } else {
            ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER
        }
        if (target == shownHeight) return
        growTween?.stop()
        val from = shownHeight
        growTween = Motion.run(
            durationMillis = if (animate) GROW_MILLIS else 0,
            onFrame = { progress -> applyHeight(from + ((target - from) * progress).toInt()) },
            onDone = { applyHeight(target) },
        )
    }

    private fun applyHeight(height: Int) {
        if (height == shownHeight) return
        shownHeight = height
        scrollPane.preferredSize = Dimension(1, height)
        (scrollPane.parent as? JComponent)?.revalidate()
    }
}

/** The rounded field the text sits in. Its edge turns accent-coloured while you are typing in it. */
private class InputSurface(private val field: JComponent) : JBPanel<InputSurface>(BorderLayout()) {

    init {
        isOpaque = false
    }

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val radius = JBUI.scale(12)
            canvas.color = Ui.CARD_SURFACE
            canvas.fillRoundRect(0, 0, width - 1, height - 1, radius, radius)
            canvas.color = if (field.hasFocus()) Ui.ACCENT else Ui.CARD_BORDER
            canvas.stroke = BasicStroke(if (field.hasFocus()) JBUI.scale(1).toFloat() * 1.5f else JBUI.scale(1).toFloat())
            canvas.drawRoundRect(0, 0, width - 1, height - 1, radius, radius)
        } finally {
            canvas.dispose()
        }
    }
}

private enum class SendLook { DISABLED, SEND, STOP }

/**
 * The round send button, which becomes a stop button while Claude is working and there is nothing
 * typed to send. Press shrinks it a few percent: the click is acknowledged before anything else
 * on screen has had time to respond.
 */
private class SendButton(private val onPress: () -> Unit) : JComponent() {

    var look: SendLook = SendLook.DISABLED
        set(value) {
            if (field == value) return
            field = value
            cursor = Cursor.getPredefinedCursor(if (value == SendLook.DISABLED) Cursor.DEFAULT_CURSOR else Cursor.HAND_CURSOR)
            repaint()
        }

    private var hoverMix = 0.0
    private var pressMix = 0.0
    private var hoverTween: Timer? = null
    private var pressTween: Timer? = null

    init {
        isOpaque = false
        toolTipText = "Send (Enter)"
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(event: MouseEvent) = animateHover(1.0)

            override fun mouseExited(event: MouseEvent) {
                animateHover(0.0)
                animatePress(0.0)
            }

            override fun mousePressed(event: MouseEvent) = animatePress(1.0)

            override fun mouseReleased(event: MouseEvent) {
                animatePress(0.0)
                if (look != SendLook.DISABLED && contains(event.point)) onPress()
            }
        })
    }

    private fun animateHover(target: Double) {
        hoverTween?.stop()
        val from = hoverMix
        hoverTween = Motion.run(PRESS_MILLIS, { progress -> hoverMix = from + (target - from) * progress; repaint() })
    }

    private fun animatePress(target: Double) {
        pressTween?.stop()
        val from = pressMix
        pressTween = Motion.run(PRESS_MILLIS, { progress -> pressMix = from + (target - from) * progress; repaint() })
    }

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(SEND_DIAMETER), JBUI.scale(SEND_DIAMETER))

    override fun getMinimumSize(): Dimension = preferredSize

    override fun getMaximumSize(): Dimension = preferredSize

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val shrink = (width * 0.07 * pressMix).toInt()
            val diameter = width - shrink * 2
            val base: Color = if (look == SendLook.DISABLED) Ui.TRACK else Ui.ACCENT
            canvas.color = if (look == SendLook.DISABLED) base else ColorUtil.mix(base, Color.WHITE, 0.14 * hoverMix)
            canvas.fillOval(shrink, shrink, diameter, diameter)

            canvas.color = if (look == SendLook.DISABLED) Ui.inkMuted else Color.WHITE
            val centerX = width / 2
            val centerY = height / 2
            if (look == SendLook.STOP) {
                val half = JBUI.scale(5)
                canvas.fillRoundRect(centerX - half, centerY - half, half * 2, half * 2, JBUI.scale(3), JBUI.scale(3))
            } else {
                canvas.stroke = BasicStroke(JBUI.scale(2).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
                val reach = JBUI.scale(5)
                canvas.drawLine(centerX, centerY + reach, centerX, centerY - reach)
                canvas.drawLine(centerX - reach, centerY - reach / 2, centerX, centerY - reach)
                canvas.drawLine(centerX + reach, centerY - reach / 2, centerX, centerY - reach)
            }
        } finally {
            canvas.dispose()
        }
    }
}

/**
 * A small button that appears over the bottom of the conversation when you have scrolled away from
 * the latest message, and fades in rather than popping, so it does not read as the page changing.
 */
internal class JumpToLatestPill(private val onJump: () -> Unit) : JBPanel<JumpToLatestPill>(FlowLayout(FlowLayout.CENTER, 0, 0)) {

    private var alpha = 0f
    private var fade: Timer? = null

    init {
        isOpaque = false
        add(ActionChip("Jump to latest  ↓", primary = true) { onJump() })
        isVisible = false
    }

    fun setShown(shown: Boolean) {
        if (shown == (alpha > 0f && isVisible)) return
        fade?.stop()
        val from = alpha
        val target = if (shown) 1f else 0f
        if (shown) isVisible = true
        fade = Motion.run(
            durationMillis = 150,
            onFrame = { progress ->
                alpha = from + (target - from) * progress.toFloat()
                repaint()
            },
            onDone = { if (!shown) isVisible = false },
        )
    }

    override fun paint(graphics: Graphics) {
        val canvas = graphics.create() as java.awt.Graphics2D
        try {
            canvas.composite = java.awt.AlphaComposite.SrcOver.derive(alpha.coerceIn(0f, 1f))
            super.paint(canvas)
        } finally {
            canvas.dispose()
        }
    }

    override fun getMaximumSize(): Dimension = preferredSize

    override fun contains(x: Int, y: Int): Boolean = isVisible && alpha > 0.05f && super.contains(x, y)
}
