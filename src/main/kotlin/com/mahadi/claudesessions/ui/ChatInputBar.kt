package com.mahadi.claudesessions.ui

import com.intellij.openapi.actionSystem.ActionManager
import com.intellij.openapi.actionSystem.IdeActions
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileChooser.FileChooser
import com.intellij.openapi.fileChooser.FileChooserDescriptor
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.openapi.util.SystemInfo
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColorUtil
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.awt.RelativePoint
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.util.ui.AsyncProcessIcon
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.mahadi.claudesessions.ChatAttachment
import com.mahadi.claudesessions.ChatAttachments
import com.mahadi.claudesessions.ChatOptions
import com.mahadi.claudesessions.ChatStatus
import com.mahadi.claudesessions.ContextWindows
import com.mahadi.claudesessions.ModelNames
import com.mahadi.claudesessions.RateLimitCache
import com.mahadi.claudesessions.RateWindow
import com.mahadi.claudesessions.SessionSettings
import com.mahadi.claudesessions.SlashCommand
import com.mahadi.claudesessions.SlashCommandCatalog
import com.mahadi.claudesessions.TranscriptMeta
import java.awt.BasicStroke
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Cursor
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Graphics
import java.awt.geom.AffineTransform
import java.awt.geom.Arc2D
import java.awt.geom.Path2D
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.FocusAdapter
import java.awt.event.FocusEvent
import java.awt.event.KeyAdapter
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.io.File
import javax.swing.JComponent
import javax.swing.ScrollPaneConstants
import javax.swing.Timer
import javax.swing.border.Border
import javax.swing.event.DocumentEvent
import javax.swing.plaf.TextUI
import javax.swing.text.View
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max

private const val MAX_VISIBLE_LINES = 10
private const val GROW_MILLIS = 120
private const val PRESS_MILLIS = 100
private const val BUTTON_DIAMETER = 28
private const val STATUS_REFRESH_MILLIS = 60_000
private const val WORKING_FRAME_MILLIS = 16
private const val WORKING_SWEEP_MILLIS = 1_400.0
private const val WORKING_SEGMENT_SHARE = 0.28
private const val WORKING_LINE_HEIGHT = 2
private const val WARN_PERCENT = 50
private const val DANGER_PERCENT = 80
private const val ASK_PLACEHOLDER = "Ask Claude to continue…"
private const val IDLE_HINT = "Enter to send  ·  Shift+Enter for a new line"
private const val RUNNING_HINT = "Ctrl+C to stop  ·  Enter to send  ·  Shift+Enter for a new line"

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

private val LOG = logger<ChatInputBar>()

/** One figure in the line under the box: its text, a warning colour when it needs one, and what it means. */
private data class StatusItem(val text: String, val tone: Color?, val tooltip: String)

/**
 * Where you talk to Claude: a text box that grows with what you type, and under it what the next
 * message will run with, in the order a person checks it, then a line of how the session is doing.
 *
 * Enter sends and Shift+Enter starts a new line, because that is what the terminal does and what
 * most chat boxes do. While Claude is working the box stays usable: a message sent then waits its
 * turn, and Ctrl+C or Esc stops the one in progress. Nothing on screen stops a turn by a click or by
 * Enter: the round button only sends, and Enter on an empty box does nothing. Images pasted or dropped on the box, and files and folders
 * picked with the paperclip, wait above the text as small chips until the message is sent.
 */
internal class ChatInputBar(private val listener: Listener) : JBPanel<ChatInputBar>(BorderLayout()) {

    interface Listener {
        fun onSend(text: String, attachments: List<ChatAttachment>)

        fun onStop()

        fun onOverrideBlock()

        /** The files open in the editor right now, for the picker's Add All Open Files. */
        fun openFiles(): List<File> = emptyList()
    }

    private var modelChoice: String? = ModelNames.migrated(SessionSettings.chatOption("model"))
    private var effortChoice: String? = SessionSettings.chatOption("effort")
    private var modeChoice: String? = SessionSettings.chatOption("mode")
    private var meta = TranscriptMeta()
    private var branch: String? = null
    private var toolCalls = 0
    private var startedMillis: Long? = null
    private var projectPath: String? = null

    val options: ChatOptions get() = ChatOptions(modelChoice, effortChoice, modeChoice)

    private var running = false
    private var blockedReason: String? = null
    private var suggestion: String? = null
    private var history: List<String> = emptyList()
    private var historyIndex = -1
    private var draftBeforeHistory = ""
    private val attachments = ArrayList<ChatAttachment>()
    private var statusItems: List<StatusItem> = emptyList()

    private val textArea = JBTextArea(1, 20).apply {
        lineWrap = true
        wrapStyleWord = true
        isOpaque = false
        border = JBUI.Borders.empty(9, 6, 9, 4)
        emptyText.text = ASK_PLACEHOLDER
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
    private val contextButton = ContextButton { showContextPicker() }
    private val slashMenu = SlashMenu(this) { command -> completeSlashCommand(command) }
    private var programmaticText = false
    private val attachmentTray = JBPanel<JBPanel<*>>(WrapRowLayout(JBUI.scale(6))).apply {
        isOpaque = false
        border = JBUI.Borders.empty(8, 8, 0, 8)
        isVisible = false
    }

    private val modelChip = DropdownChip("Model") { anchor -> choose(anchor, "Model", modelChoices(), modelChoice) { modelChoice = it; saved("model", it) } }
    private val effortChip = DropdownChip("Effort") { anchor -> choose(anchor, "Effort", EFFORTS, effortChoice) { effortChoice = it; saved("effort", it) } }
    private val modeChip = DropdownChip("Mode") { anchor -> choose(anchor, "Permission mode", MODES, modeChoice) { modeChoice = it; saved("mode", it) } }
    private val hintLabel = smallLabel(IDLE_HINT).apply { border = JBUI.Borders.emptyLeft(10) }

    private val spinner = AsyncProcessIcon("Claude is working").apply { isVisible = false }
    private val statusLabel = smallLabel()
    private val overrideChip = ActionChip("Reply anyway") { listener.onOverrideBlock() }.apply { isVisible = false }
    private val statusStrip = JBPanel<JBPanel<*>>(OverflowRowLayout(JBUI.scale(6))).apply {
        isOpaque = false
        border = JBUI.Borders.emptyTop(7)
    }
    private val statusClock = Timer(STATUS_REFRESH_MILLIS) { refreshStatus() }

    /** Repaints only the top edge, where the working line slides, so it costs almost nothing. */
    private val workingLineTimer = Timer(WORKING_FRAME_MILLIS) { repaint(0, 0, width, JBUI.scale(WORKING_LINE_HEIGHT)) }
    private var workingSinceNanos = 0L

    private var growTween: Timer? = null
    private var shownHeight = 0

    init {
        border = JBUI.Borders.compound(
            JBUI.Borders.customLine(Ui.CARD_BORDER, 1, 0, 0, 0),
            JBUI.Borders.empty(10, 18, 10, 18),
        )

        val surface = InputSurface(textArea).apply {
            add(attachmentTray, BorderLayout.NORTH)
            add(bottomAligned(contextButton, JBUI.Borders.empty(0, 6, 6, 0)), BorderLayout.WEST)
            add(scrollPane, BorderLayout.CENTER)
            add(bottomAligned(sendButton, JBUI.Borders.empty(0, 0, 6, 6)), BorderLayout.EAST)
        }

        val chips = JBPanel<JBPanel<*>>(OverflowRowLayout(JBUI.scale(6))).apply {
            isOpaque = false
            add(modelChip)
            add(effortChip)
            add(modeChip)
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
        val below = JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            add(footer, BorderLayout.NORTH)
            add(statusStrip, BorderLayout.SOUTH)
        }

        add(surface, BorderLayout.CENTER)
        add(below, BorderLayout.SOUTH)

        installKeys()
        installAttachmentTransfer(surface)
        installPasteShortcut()
        textArea.document.addDocumentListener(object : com.intellij.ui.DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) {
                updateHeight(animate = true)
                updateSendLook()
                if (programmaticText) slashMenu.close() else updateSlashMenu()
            }
        })
        scrollPane.addComponentListener(object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) = updateHeight(animate = false)
        })
        refreshChips()
        refreshStatus()
        updateSendLook()
        shownHeight = minimumHeight()
        scrollPane.preferredSize = Dimension(1, shownHeight)
    }

    val inputComponent: JComponent get() = textArea

    override fun addNotify() {
        super.addNotify()
        statusClock.start()
        refreshStatus()
    }

    override fun removeNotify() {
        slashMenu.close()
        statusClock.stop()
        workingLineTimer.stop()
        super.removeNotify()
    }

    fun setMeta(newMeta: TranscriptMeta, branchName: String?) {
        meta = newMeta
        branch = branchName
        refreshChips()
        refreshStatus()
    }

    /** What the line under the box says about the session itself: tool calls so far, when it began, and where it runs. */
    fun setActivity(toolCallCount: Int, sessionStartMillis: Long?, folder: String?) {
        toolCalls = toolCallCount
        startedMillis = sessionStartMillis
        projectPath = folder
        refreshStatus()
    }

    /** Earlier prompts, oldest first, for the Up arrow to walk back through. */
    fun setHistory(prompts: List<String>) {
        history = prompts
    }

    fun setRunning(isRunning: Boolean, statusText: String?) {
        running = isRunning
        if (isRunning) suggestion = null
        hintLabel.text = if (isRunning) RUNNING_HINT else IDLE_HINT
        spinner.isVisible = isRunning
        if (isRunning) spinner.resume() else spinner.suspend()
        statusLabel.text = statusText.orEmpty()
        statusLabel.foreground = if (isRunning) UIUtil.getLabelForeground() else Ui.inkMuted
        showWorkingLine(isRunning)
        updateSendLook()
        showPlaceholder()
    }

    private fun showWorkingLine(isRunning: Boolean) {
        if (isRunning == workingLineTimer.isRunning) return
        if (isRunning && Motion.enabled) {
            workingSinceNanos = System.nanoTime()
            workingLineTimer.start()
        } else {
            workingLineTimer.stop()
        }
        repaint(0, 0, width, JBUI.scale(WORKING_LINE_HEIGHT))
    }

    /**
     * While Claude works, a short accent line slides along the top edge of the box, over the
     * hairline that is there anyway. The small spinner by the clock was easy to miss; this sits
     * where the eye already is. It moves at a constant speed, like any progress bar, and is
     * painted after the border so the hairline does not cover it.
     */
    override fun paintChildren(graphics: Graphics) {
        super.paintChildren(graphics)
        if (!workingLineTimer.isRunning || width <= 0) return
        val canvas = graphics.create() as java.awt.Graphics2D
        try {
            val elapsedMillis = (System.nanoTime() - workingSinceNanos) / 1_000_000.0
            val phase = (elapsedMillis % WORKING_SWEEP_MILLIS) / WORKING_SWEEP_MILLIS
            val segment = (width * WORKING_SEGMENT_SHARE).toFloat()
            val left = (-segment + (width + segment) * phase).toFloat()
            val clear = ColorUtil.withAlpha(Ui.ACCENT, 0.0)
            canvas.paint = java.awt.LinearGradientPaint(
                left, 0f, left + segment, 0f,
                floatArrayOf(0f, 0.5f, 1f),
                arrayOf(clear, Ui.ACCENT, clear),
            )
            canvas.fillRect(left.toInt(), 0, segment.toInt() + 1, JBUI.scale(WORKING_LINE_HEIGHT))
        } finally {
            canvas.dispose()
        }
    }

    /** Claude Code's guess at the next message, shown as grey text in the empty box. Tab or the Right arrow takes it. */
    fun setSuggestion(text: String?) {
        suggestion = text?.trim()?.takeIf { it.isNotEmpty() }
        showPlaceholder()
    }

    private fun showPlaceholder() {
        val placeholder = textArea.emptyText
        val offered = suggestion?.takeIf { blockedReason == null && !running }
        if (offered == null) {
            placeholder.text = blockedReason ?: ASK_PLACEHOLDER
        } else {
            placeholder.text = offered
            placeholder.appendText("    Tab", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
        textArea.repaint()
    }

    private fun takeSuggestion(): Boolean {
        val offered = suggestion?.takeIf { textArea.text.isEmpty() && blockedReason == null && !running } ?: return false
        suggestion = null
        setTextQuietly(offered)
        textArea.caretPosition = offered.length
        showPlaceholder()
        return true
    }

    /** Disables typing and says why, for a session another window is already driving. */
    fun setBlocked(reason: String?) {
        blockedReason = reason
        textArea.isEditable = reason == null
        showPlaceholder()
        textArea.toolTipText = reason
        contextButton.usable = reason == null
        overrideChip.isVisible = reason != null
        updateSendLook()
        textArea.repaint()
    }

    fun focusInput() {
        textArea.requestFocusInWindow()
    }

    /** Redraws the line under the box from what is known now. Cheap, and does nothing when the words have not changed. */
    fun refreshStatus() {
        val items = currentStatusItems()
        if (items == statusItems) return
        statusItems = items
        statusStrip.removeAll()
        items.forEach { item -> statusStrip.add(Chip(item.text, item.tone).apply { toolTipText = item.tooltip }) }
        statusStrip.revalidate()
        statusStrip.repaint()
    }

    /** Most useful first, because a narrow box drops the last ones: how full the conversation is, the limits, then the rest. */
    private fun currentStatusItems(): List<StatusItem> = buildList {
        val nowSeconds = System.currentTimeMillis() / 1000
        contextItem()?.let(::add)
        val limits = RateLimitCache.current()
        limitItem("5h", "Five-hour limit", limits?.fiveHour, nowSeconds)?.let(::add)
        limitItem("7d", "Seven-day limit", limits?.sevenDay, nowSeconds)?.let(::add)
        if (toolCalls > 0) add(StatusItem("tools $toolCalls", null, "$toolCalls tool calls in this session"))
        startedMillis?.let { started ->
            add(StatusItem("up ${ChatStatus.span(nowSeconds - started / 1000)}", null, "This session began ${ChatStatus.span(nowSeconds - started / 1000)} ago"))
        }
        projectPath?.takeIf { it.isNotBlank() }?.let { add(StatusItem(ChatStatus.shortPath(it, System.getProperty("user.home").orEmpty()), null, it)) }
        branch?.takeIf { it.isNotBlank() && it != "HEAD" }?.let { add(StatusItem(it, null, "Git branch")) }
    }

    private fun contextItem(): StatusItem? {
        val used = meta.contextTokens ?: return null
        val window = ContextWindows.of(meta.model)?.takeIf { it > 0 }
        val tooltip = if (window == null) "%,d tokens in the conversation so far".format(used) else "%,d of %,d tokens used".format(used, window)
        return StatusItem("ctx ${ChatStatus.context(used, window)}", toneFor(window?.let { (used * 100 / it).toInt() }), tooltip)
    }

    private fun limitItem(label: String, name: String, window: RateWindow?, nowSeconds: Long): StatusItem? {
        if (window == null || window.resetsAtSeconds <= nowSeconds) return null
        val percent = ChatStatus.percent(window.usedFraction)
        val resets = ChatStatus.span(window.resetsAtSeconds - nowSeconds)
        return StatusItem("$label $percent% ($resets)", toneFor(percent), "$name: $percent% used, starts over in $resets")
    }

    private fun toneFor(percent: Int?): Color? = when {
        percent == null -> null
        percent >= DANGER_PERCENT -> Ui.BAD
        percent >= WARN_PERCENT -> Ui.ATTENTION
        else -> null
    }

    private fun smallLabel(text: String = ""): JBLabel = JBLabel(text).apply {
        font = JBFont.small()
        foreground = Ui.inkMuted
    }

    private fun bottomAligned(button: JComponent, padding: Border): JComponent =
        JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            border = padding
            add(button, BorderLayout.SOUTH)
        }

    private fun saved(name: String, value: String?) {
        SessionSettings.setChatOption(name, value)
        refreshChips()
    }

    private fun refreshChips() {
        modelChip.setLabel(ModelNames.label(modelChoice) ?: ModelNames.label(meta.model) ?: "Model")
        effortChip.setLabel(EFFORTS.labelOf(effortChoice) ?: EFFORTS.labelOf(meta.effort) ?: "Effort")
        modeChip.setLabel(MODES.labelOf(modeChoice) ?: MODES.labelOf(meta.permissionMode) ?: "Mode")
        (modelChip.parent as? JComponent)?.revalidate()
    }

    private fun List<Pair<String?, String>>.labelOf(value: String?): String? =
        value?.let { wanted -> firstOrNull { it.first == wanted }?.second }

    /** The session's own model is named on the first row, so "Session default" says what it would run. */
    private fun modelChoices(): List<Pair<String?, String>> {
        val current = ModelNames.label(meta.model)
        val default = if (current == null) "Session default" else "Session default ($current)"
        return listOf<Pair<String?, String>>(null to default) + ModelNames.CHOICES.map { it.id to it.label }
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

    // -- attachments ---------------------------------------------------------------------------

    /** Paste and drop both land here: the text box keeps pasting text as before, and anything else goes to the tray. */
    private fun installAttachmentTransfer(surface: JComponent) {
        val accepting = { blockedReason == null }
        textArea.transferHandler = AttachmentTransferHandler(textArea.transferHandler, accepting, ::addAttachments)
        surface.transferHandler = AttachmentTransferHandler(null, accepting, ::addAttachments)
    }

    private fun addAttachments(added: List<ChatAttachment>): Boolean {
        val fresh = added.filterNot { candidate -> candidate is ChatAttachment.FileReference && attachments.any { it is ChatAttachment.FileReference && it.path == candidate.path } }
        val room = (ChatAttachments.MAX_ATTACHMENTS - attachments.size).coerceAtLeast(0)
        attachments.addAll(fresh.take(room))
        refreshAttachments()
        return true
    }

    private fun removeAttachment(attachment: ChatAttachment) {
        attachments.remove(attachment)
        refreshAttachments()
    }

    private fun refreshAttachments() {
        attachmentTray.removeAll()
        attachments.forEach { attachment -> attachmentTray.add(AttachmentChip(attachment) { removeAttachment(attachment) }) }
        attachmentTray.isVisible = attachments.isNotEmpty()
        updateSendLook()
        revalidate()
        repaint()
    }

    private fun projectFolder(): File? = projectPath?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isDirectory }

    private fun showContextPicker() {
        if (blockedReason != null) return
        ContextPicker.show(contextButton, projectFolder(), listener::openFiles, ::addPaths, ::browseFiles)
    }

    /** Global Files and Folders: anything on the disk, opening in the session's project folder. */
    private fun browseFiles() {
        val descriptor = FileChooserDescriptor(true, true, false, false, false, true).withTitle("Global Files and Folders")
        val start = projectFolder()?.let { LocalFileSystem.getInstance().findFileByIoFile(it) }
        FileChooser.chooseFiles(descriptor, null, start) { chosen -> addPaths(chosen.map { File(it.path) }) }
    }

    private fun addPaths(paths: List<File>) {
        addAttachments(paths.map(ChatAttachments::fromFile))
        focusInput()
    }

    /**
     * Cmd+V is registered with the IDE for this box, so it comes here whatever the IDE does with Paste
     * elsewhere. A copied image or files become attachments; anything else is pasted as text.
     */
    private fun installPasteShortcut() {
        val pasteKeys = ActionManager.getInstance().getAction(IdeActions.ACTION_PASTE).shortcutSet
        DumbAwareAction.create { pasteFromClipboard() }.registerCustomShortcutSet(pasteKeys, textArea, null)
    }

    private fun pasteFromClipboard() {
        val contents = CopyPasteManager.getInstance().contents
        LOG.info("Paste pressed in the reply box (clipboard offers ${contents?.transferDataFlavors?.map { it.mimeType.substringBefore(';') }})")
        val found = if (blockedReason == null) contents?.let(ClipboardAttachments::attachmentsIn) else null
        if (found != null) addAttachments(found) else textArea.paste()
    }

    // -- typing --------------------------------------------------------------------------------

    private fun installKeys() {
        textArea.addKeyListener(object : KeyAdapter() {
            override fun keyPressed(event: KeyEvent) {
                when {
                    slashMenu.isOpen && event.modifiersEx == 0 && slashMenu.handleKey(event.keyCode) -> event.consume()

                    event.keyCode == KeyEvent.VK_ENTER && event.isShiftDown -> {
                        textArea.replaceSelection("\n")
                        event.consume()
                    }

                    event.keyCode == KeyEvent.VK_ENTER && !event.isAltDown && !event.isMetaDown -> {
                        submit()
                        event.consume()
                    }

                    (event.keyCode == KeyEvent.VK_TAB || event.keyCode == KeyEvent.VK_RIGHT) && event.modifiersEx == 0 && takeSuggestion() -> event.consume()

                    event.keyCode == KeyEvent.VK_C && isStopChord(event) -> {
                        listener.onStop()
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
                slashMenu.close()
                parent?.repaint()
            }
        })
    }

    /** Ctrl+C while Claude is working. Off the Mac, Ctrl+C is Copy, so it only stops when no text is selected to copy. */
    private fun isStopChord(event: KeyEvent): Boolean =
        running && event.isControlDown && !event.isMetaDown && !event.isAltDown && !event.isShiftDown &&
            (SystemInfo.isMac || textArea.selectedText == null)

    private fun caretOnFirstLine(): Boolean = textArea.getLineOfOffset(textArea.caretPosition) == 0

    private fun caretOnLastLine(): Boolean =
        textArea.getLineOfOffset(textArea.caretPosition) == textArea.lineCount - 1

    private fun showEarlierPrompt(): Boolean {
        if (history.isEmpty() || historyIndex >= history.size - 1) return false
        if (historyIndex == -1) draftBeforeHistory = textArea.text
        historyIndex++
        setTextQuietly(history[history.size - 1 - historyIndex])
        return true
    }

    private fun showLaterPrompt(): Boolean {
        if (historyIndex < 0) return false
        historyIndex--
        setTextQuietly(if (historyIndex < 0) draftBeforeHistory else history[history.size - 1 - historyIndex])
        return true
    }

    // -- the / menu ---------------------------------------------------------------------------

    internal val slashPanel: SlashMenuPanel get() = slashMenu.panel

    /** Opens, narrows or closes the menu for what is in the box. Also what runs when the commands have just arrived. */
    private fun updateSlashMenu() {
        val query = slashQueryOf(textArea.text)
        val commands = query?.let { SlashCommandCatalog.lookup(projectPath, ::updateSlashMenu) }
        slashMenu.update(query, commands)
    }

    private fun completeSlashCommand(command: SlashCommand) {
        setTextQuietly("/${command.name} ")
        textArea.caretPosition = textArea.text.length
    }

    /** For text the box puts in itself (an earlier message, a suggestion, a chosen command): the menu opens only for what is typed. */
    private fun setTextQuietly(text: String) {
        programmaticText = true
        try {
            textArea.text = text
        } finally {
            programmaticText = false
        }
    }

    private fun submit() {
        val text = textArea.text.trim()
        val nothingToSend = text.isEmpty() && attachments.isEmpty()
        when {
            blockedReason != null -> return
            nothingToSend -> return
            else -> {
                historyIndex = -1
                suggestion = null
                showPlaceholder()
                textArea.text = ""
                val sent = attachments.toList()
                attachments.clear()
                refreshAttachments()
                listener.onSend(text, sent)
            }
        }
    }

    private fun updateSendLook() {
        sendButton.look = when {
            blockedReason != null -> SendLook.DISABLED
            textArea.text.isNotBlank() || attachments.isNotEmpty() -> SendLook.SEND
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

private enum class SendLook { DISABLED, SEND }

/**
 * A round button that acknowledges the pointer before anything else on screen has had time to
 * respond: it lightens on hover and shrinks a few percent while pressed.
 */
private abstract class RoundButton : JComponent() {

    protected var hoverMix = 0.0
    protected var pressMix = 0.0
    private var hoverTween: Timer? = null
    private var pressTween: Timer? = null

    protected abstract val isActive: Boolean

    protected abstract fun onClick()

    init {
        isOpaque = false
        addMouseListener(object : MouseAdapter() {
            override fun mouseEntered(event: MouseEvent) = animateHover(1.0)

            override fun mouseExited(event: MouseEvent) {
                animateHover(0.0)
                animatePress(0.0)
            }

            override fun mousePressed(event: MouseEvent) = animatePress(1.0)

            override fun mouseReleased(event: MouseEvent) {
                animatePress(0.0)
                if (isActive && contains(event.point)) onClick()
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

    protected fun pressInset(): Int = (width * 0.07 * pressMix).toInt()

    override fun getPreferredSize(): Dimension = Dimension(JBUI.scale(BUTTON_DIAMETER), JBUI.scale(BUTTON_DIAMETER))

    override fun getMinimumSize(): Dimension = preferredSize

    override fun getMaximumSize(): Dimension = preferredSize
}

/** The paperclip that opens the Context picker. It has no fill until the pointer is over it, so it stays out of the way of the text. */
private class ContextButton(private val onPress: () -> Unit) : RoundButton() {

    var usable: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            cursor = Cursor.getPredefinedCursor(if (value) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
            repaint()
        }

    override val isActive: Boolean get() = usable

    init {
        toolTipText = "Add files, folders or images"
        cursor = Cursor.getPredefinedCursor(Cursor.HAND_CURSOR)
    }

    override fun onClick() = onPress()

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val shrink = pressInset()
            val diameter = width - shrink * 2
            if (usable && hoverMix > 0) {
                canvas.color = ColorUtil.withAlpha(Ui.TRACK, hoverMix)
                canvas.fillOval(shrink, shrink, diameter, diameter)
            }
            canvas.color = if (usable) ColorUtil.mix(Ui.inkMuted, Ui.ink, hoverMix) else ColorUtil.withAlpha(Ui.inkMuted, 0.5)
            val side = JBUI.scale(CLIP_SIDE).toDouble()
            canvas.transform(AffineTransform().apply {
                translate((width - side) / 2, (height - side) / 2)
                scale(side / CLIP_BOX, side / CLIP_BOX)
            })
            canvas.stroke = BasicStroke(CLIP_STROKE, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            canvas.draw(paperclip())
        } finally {
            canvas.dispose()
        }
    }

    /** A paperclip drawn in a 24 by 24 box: straight runs joined by three half circles, the way the usual icon sets draw it. */
    private fun paperclip(): Path2D.Double = Path2D.Double().apply {
        moveTo(21.44, 11.05)
        lineTo(12.25, 20.24)
        halfCircle(12.25, 20.24, 3.76, 11.75)
        lineTo(12.95, 2.56)
        halfCircle(12.95, 2.56, 18.61, 8.22)
        lineTo(9.41, 17.41)
        halfCircle(9.41, 17.41, 6.58, 14.58)
        lineTo(15.07, 6.10)
    }

    /** Joins the current point to the next one by the half circle that turns clockwise on screen. */
    private fun Path2D.Double.halfCircle(fromX: Double, fromY: Double, toX: Double, toY: Double) {
        val centerX = (fromX + toX) / 2
        val centerY = (fromY + toY) / 2
        val radius = hypot(toX - fromX, toY - fromY) / 2
        val startDegrees = Math.toDegrees(atan2(centerY - fromY, fromX - centerX))
        append(Arc2D.Double(centerX - radius, centerY - radius, radius * 2, radius * 2, startDegrees, -180.0, Arc2D.OPEN), true)
    }

    private companion object {
        const val CLIP_BOX = 24.0
        const val CLIP_SIDE = 15
        const val CLIP_STROKE = 2.0f
    }
}

/** The send button. It only ever sends: it is greyed out when there is nothing to send, also while Claude is working. */
private class SendButton(private val onPress: () -> Unit) : RoundButton() {

    var look: SendLook = SendLook.DISABLED
        set(value) {
            if (field == value) return
            field = value
            cursor = Cursor.getPredefinedCursor(if (value == SendLook.DISABLED) Cursor.DEFAULT_CURSOR else Cursor.HAND_CURSOR)
            repaint()
        }

    override val isActive: Boolean get() = look != SendLook.DISABLED

    init {
        toolTipText = "Send (Enter)"
    }

    override fun onClick() = onPress()

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val shrink = pressInset()
            val diameter = width - shrink * 2
            val base: Color = if (look == SendLook.DISABLED) Ui.TRACK else Ui.ACCENT
            canvas.color = if (look == SendLook.DISABLED) base else ColorUtil.mix(base, Color.WHITE, 0.14 * hoverMix)
            canvas.fillOval(shrink, shrink, diameter, diameter)

            canvas.color = if (look == SendLook.DISABLED) Ui.inkMuted else Color.WHITE
            val centerX = width / 2
            val centerY = height / 2
            canvas.stroke = BasicStroke(JBUI.scale(2).toFloat(), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
            val reach = JBUI.scale(5)
            canvas.drawLine(centerX, centerY + reach, centerX, centerY - reach)
            canvas.drawLine(centerX - reach, centerY - reach / 2, centerX, centerY - reach)
            canvas.drawLine(centerX + reach, centerY - reach / 2, centerX, centerY - reach)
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
