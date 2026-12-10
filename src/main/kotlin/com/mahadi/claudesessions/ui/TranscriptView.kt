package com.mahadi.claudesessions.ui

import com.google.gson.JsonObject
import com.intellij.icons.AllIcons
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.application.ModalityState
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.ide.CopyPasteManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.ColoredListCellRenderer
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.SimpleTextAttributes
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBPanel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import com.mahadi.claudesessions.ChatAttachment
import com.mahadi.claudesessions.ChatAttachments
import com.mahadi.claudesessions.ChatListener
import com.mahadi.claudesessions.ClaudeBinaryLocator
import com.mahadi.claudesessions.ClaudeChatProcess
import com.mahadi.claudesessions.ClaudeSessionVirtualFile
import com.mahadi.claudesessions.ClaudeTranscriptReader
import com.mahadi.claudesessions.ContextWindows
import com.mahadi.claudesessions.EntryImage
import com.mahadi.claudesessions.EntryKind
import com.mahadi.claudesessions.PermissionRequest
import com.mahadi.claudesessions.RateLimitCache
import com.mahadi.claudesessions.RateLimits
import com.mahadi.claudesessions.SessionFileTracker
import com.mahadi.claudesessions.SessionResumer
import com.mahadi.claudesessions.SessionTags
import com.mahadi.claudesessions.TranscriptEntry
import com.mahadi.claudesessions.TranscriptMeta
import com.mahadi.claudesessions.TranscriptTail
import com.mahadi.claudesessions.TailUpdate
import com.mahadi.claudesessions.UsageProbe
import com.mahadi.claudesessions.askedQuestionsOf
import com.mahadi.claudesessions.model.ClaudeSession
import java.awt.BorderLayout
import java.awt.Color
import java.awt.Dimension
import java.awt.FlowLayout
import java.awt.Rectangle
import java.awt.datatransfer.StringSelection
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import javax.swing.JButton
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.ListSelectionModel
import javax.swing.OverlayLayout
import javax.swing.Scrollable
import javax.swing.Timer
import javax.swing.event.DocumentEvent

private val LOG = logger<TranscriptView>()

private const val HEADER_TAG_LIMIT = 4
private const val SEARCH_WIDTH = 260
private const val MAX_NOTE_VALUE = 200
private const val RENDER_BATCH = 40
private const val POLL_MILLIS = 450L
private const val LIVE_RENDER_MILLIS = 90
private const val MIN_WORKED_MILLIS = 5_000L
private const val BOTTOM_TOLERANCE = 24
private const val EXTERNAL_ACTIVITY_MILLIS = 8_000L
private const val OWN_ACTIVITY_GRACE_MILLIS = 5_000L
private const val INTERRUPT_PREFIX = "[Request interrupted"

/** What Claude Code answers when a tool is called that no server in this session provides. */
private val MISSING_TOOL = Regex("No such tool available: (mcp__[\\w-]+)")

private class RenderedEntry(val entry: TranscriptEntry, val blocks: List<MarkdownBlock>)

private class PendingPrompt(val text: String, val card: MessageCard)

/**
 * One session as a live conversation: the header carrying its identity, a search strip, the
 * messages, and under them the box you reply from.
 *
 * The messages follow the transcript file as it grows, so a session running anywhere else shows up
 * here as it happens, and one run from this tab streams in as it is written. A person's two kinds
 * of turn get a card each. Everything Claude does between them, the tool calls and the thinking, is
 * kept to one quiet line apiece and opened only on demand, because that is most of a session by
 * volume and rarely what you came looking for.
 */
class TranscriptView(
    private val project: Project,
    private val session: ClaudeSession,
) : JBPanel<TranscriptView>(BorderLayout()) {

    private var filesTouched: List<String> = emptyList()

    private val messages = MessageColumn()
    private val scrollPane = JBScrollPane(messages)
    private val tail = TranscriptTail(session.transcriptPath)
    private val pill = JumpToLatestPill { stickAndScrollToBottom() }

    private val searchableRows = ArrayList<SearchableRow>()
    private val toolRows = HashMap<String, ToolRow>()
    private val missingToolsNoted = HashSet<String>()
    private var activityGroup: ActivityGroup? = null
    private var placeholder: JComponent? = null

    private var turnStartMillis: Long? = null
    private var turnEndMillis: Long? = null
    private var turnFooter: WorkedRow? = null

    /** Rows that exist only on screen and always sit last: a half-written reply, a question, a not-yet-saved prompt. */
    private val transients = ArrayList<JComponent>()
    private val pendingPrompts = ArrayDeque<PendingPrompt>()
    private val permissionCards = ArrayList<JComponent>()

    /** A question's card by the id of Claude's tool call, so the permission request for it finds the card already on screen. */
    private val questionCards = HashMap<String, QuestionCard>()
    private var liveCard: LiveReplyCard? = null
    private var liveText = ""
    private val liveTimer = Timer(LIVE_RENDER_MILLIS) { renderLive() }.apply { isRepeats = false }

    private var meta = TranscriptMeta()
    private val userPrompts = ArrayList<String>()
    private var toolCalls = 0
    private var firstEntryMillis: Long? = null

    private var loaded = false
    private var disposed = false
    private var poller: ScheduledFuture<*>? = null

    private var stickToBottom = true
    private var programmaticScroll = false

    private var chat: ClaudeChatProcess? = null
    private var turnsInFlight = 0
    private var stopRequested = false
    private var runningSinceMillis: Long? = null
    private var currentActivity: String? = null
    private val workingTimer = Timer(1000) { refreshRunning() }

    private var lastOwnActivityMillis = 0L
    private var externalUntilMillis = 0L
    private var blockOverridden = false
    private val externalTimer = Timer(1000) { expireExternalBlock() }

    private val searchField = SearchTextField(false)
    private val matchLabel = JBLabel().apply {
        font = JBFont.small()
        foreground = Ui.inkMuted
    }
    private val previousChip = ActionChip("↑") { step(-1) }.apply { toolTipText = "Previous match" }
    private val nextChip = ActionChip("↓") { step(1) }.apply { toolTipText = "Next match" }

    private var matches: List<SearchableRow> = emptyList()
    private var currentMatch = -1

    private val inputBar: ChatInputBar = ChatInputBar(object : ChatInputBar.Listener {
        override fun onSend(text: String, attachments: List<ChatAttachment>) = sendPrompt(text, attachments)

        override fun onStop() = stopTurn()

        override fun onOverrideBlock() {
            blockOverridden = true
            inputBar.setBlocked(null)
        }

        override fun openFiles(): List<File> =
            FileEditorManager.getInstance(project).openFiles.filter { it.isInLocalFileSystem && it !is ClaudeSessionVirtualFile }.map { File(it.path) }
    })

    /**
     * Icon leads, text follows — the layout every `JButton` uses, so nothing can land on top of
     * anything else. Putting the icon after the text meant the button kept the width it was sized
     * at before the file count was known, and the longer text then ran under the icon.
     */
    private val filesTouchedButton = JButton(AllIcons.General.ArrowDown).apply {
        iconTextGap = JBUI.scale(6)
        isFocusable = false
        isVisible = false
        font = JBFont.small()
        addActionListener { showFilesTouchedPopup() }
    }

    /** Set once the file on disk has been read and shown; tests wait on it. */
    internal val isLoaded: Boolean get() = loaded

    init {
        background = UIUtil.getPanelBackground()

        add(
            JBPanel<JBPanel<*>>(BorderLayout()).apply {
                background = UIUtil.getPanelBackground()
                border = JBUI.Borders.customLine(Ui.CARD_BORDER, 0, 0, 1, 0)
                add(buildHeader(), BorderLayout.CENTER)
            },
            BorderLayout.NORTH,
        )
        add(buildConversation(), BorderLayout.CENTER)
        add(inputBar, BorderLayout.SOUTH)

        showSessionFacts()
        loadAsync()
    }

    /** The box to type in, so a tab opened to reply is ready for the first keystroke. */
    fun preferredFocus(): JComponent = inputBar.inputComponent

    /** Fills in the 5h and 7d figures for a tab opened to read, without sending anything. */
    fun refreshUsage() {
        UsageProbe.refreshIfStale { onEdt { if (!disposed) inputBar.refreshStatus() } }
    }

    fun dispose() {
        disposed = true
        poller?.cancel(false)
        liveTimer.stop()
        workingTimer.stop()
        externalTimer.stop()
        chat?.close()
        chat = null
    }

    private fun buildConversation(): JComponent {
        scrollPane.apply {
            border = JBUI.Borders.empty()
            viewport.isOpaque = false
            isOpaque = false
            verticalScrollBar.unitIncrement = JBUI.scale(16)
            alignmentX = 0.5f
            alignmentY = 1.0f
        }
        // OverlayLayout lines the children's alignment points up, so both share the bottom edge:
        // with the scroll pane at 0.5 the pill landed halfway up the conversation.
        pill.alignmentX = 0.5f
        pill.alignmentY = 1.0f
        pill.border = JBUI.Borders.emptyBottom(14)

        val bar = scrollPane.verticalScrollBar
        var lastValue = bar.value
        bar.addAdjustmentListener {
            if (bar.value == lastValue) return@addAdjustmentListener
            lastValue = bar.value
            if (!programmaticScroll) {
                stickToBottom = isAtBottom()
                pill.setShown(!stickToBottom)
            }
        }
        // A wider or narrower window re-wraps everything, which moves the bottom; stay on it.
        val stayOnBottom = object : ComponentAdapter() {
            override fun componentResized(event: ComponentEvent) {
                if (loaded && stickToBottom) ApplicationManager.getApplication().invokeLater { scrollToBottom() }
            }
        }
        messages.addComponentListener(stayOnBottom)
        // The reply box growing (a long message, a pasted picture) shrinks the conversation from below
        // and used to hide the last rows, such as a question's Send answer button, under it.
        scrollPane.viewport.addComponentListener(stayOnBottom)

        // The pill goes first so it is painted over the conversation, not under it.
        return JBPanel<JBPanel<*>>().apply {
            layout = OverlayLayout(this)
            isOpaque = false
            add(pill)
            add(scrollPane)
        }
    }

    private fun isAtBottom(): Boolean {
        val bar = scrollPane.verticalScrollBar
        return bar.value + bar.visibleAmount >= bar.maximum - JBUI.scale(BOTTOM_TOLERANCE)
    }

    private fun scrollToBottom() {
        programmaticScroll = true
        try {
            scrollPane.validate()
            val bar = scrollPane.verticalScrollBar
            bar.value = bar.maximum
        } finally {
            programmaticScroll = false
        }
        pill.setShown(false)
    }

    private fun stickAndScrollToBottom() {
        stickToBottom = true
        scrollToBottom()
    }

    /**
     * Two short rows: the title with its buttons, then the facts with the search box. It used to
     * be four rows (title, chips, Files touched, search) that took about 150px from the
     * conversation while the right half of the header stood empty.
     */
    private fun buildHeader(): JComponent {
        val title = JBLabel(session.title).apply { font = JBFont.label().asBold().biggerOn(1f) }
        val buttons = JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.RIGHT, JBUI.scale(6), 0)).apply {
            isOpaque = false
            add(filesTouchedButton)
            add(openInTerminalButton())
        }
        val titleRow = JBPanel<JBPanel<*>>(BorderLayout(JBUI.scale(12), 0)).apply {
            isOpaque = false
            add(title, BorderLayout.CENTER)
            add(buttons, BorderLayout.EAST)
        }
        val factsRow = JBPanel<JBPanel<*>>(BorderLayout(JBUI.scale(12), 0)).apply {
            isOpaque = false
            border = JBUI.Borders.emptyTop(6)
            add(metaChips(), BorderLayout.CENTER)
            add(buildSearchStrip(), BorderLayout.EAST)
        }
        return JBPanel<JBPanel<*>>(BorderLayout()).apply {
            isOpaque = false
            border = JBUI.Borders.empty(8, 18, 8, 18)
            add(titleRow, BorderLayout.NORTH)
            add(factsRow, BorderLayout.SOUTH)
        }
    }

    /**
     * Find, rather than filter: a match is scrolled to and marked, and every other message stays
     * where it was. Hiding the non-matching cards would take away the thing that makes a match
     * worth finding: what was said around it.
     */
    private fun buildSearchStrip(): JComponent {
        searchField.textEditor.emptyText.text = "Search this conversation…"
        searchField.toolTipText = "Matches message text, tool commands and tool output"
        searchField.preferredSize = Dimension(JBUI.scale(SEARCH_WIDTH), searchField.preferredSize.height)
        searchField.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(event: DocumentEvent) = applySearch()
        })
        searchField.textEditor.addActionListener { step(1) }

        return JBPanel<JBPanel<*>>(FlowLayout(FlowLayout.RIGHT, JBUI.scale(5), 0)).apply {
            isOpaque = false
            add(matchLabel)
            add(searchField)
            add(previousChip)
            add(nextChip)
        }
    }

    /** Laid out as a row that drops what does not fit, so a narrow tab loses a chip instead of breaking the header. */
    private fun metaChips(): JComponent =
        JBPanel<JBPanel<*>>(OverflowRowLayout(JBUI.scale(4))).apply {
            isOpaque = false
            add(Chip(session.projectName, Ui.ACCENT))
            add(Chip(SimpleDateFormat("MMM d, yyyy · HH:mm").format(Date(session.lastModifiedMillis))))
            add(Chip("${session.messageCount} messages"))
            session.model?.let { add(Chip(it)) }
            session.gitBranch?.takeIf { it.isNotBlank() && it != "HEAD" }?.let { add(Chip(it)) }
            SessionTags.all(session).take(HEADER_TAG_LIMIT).forEach { add(Chip("#$it")) }
        }

    private fun loadAsync() {
        val exists = session.transcriptPath.toFile().isFile
        placeholder = Ui.mutedRow(if (exists) "Loading conversation…" else "New session in ${session.projectName}. Ask Claude something below to begin.")
        messages.add(placeholder)

        ApplicationManager.getApplication().executeOnPooledThread {
            val update = try {
                synchronized(tail) { tail.poll() }
            } catch (throwable: Throwable) {
                LOG.warn("Could not read transcript ${session.transcriptPath}", throwable)
                null
            }
            val touched = try {
                SessionFileTracker.filesTouched(session.transcriptPath)
            } catch (throwable: Throwable) {
                emptyList()
            }
            // Parsing happens here, off the UI thread; only the Swing components are built on it.
            val rendered = update?.entries?.map { RenderedEntry(it, blocksFor(it)) } ?: emptyList()

            ApplicationManager.getApplication().invokeLater({
                if (disposed) return@invokeLater
                update?.let { mergeMeta(it) }
                if (rendered.isEmpty() && exists) {
                    placeholder?.let { (it as? JBLabel)?.text = "No readable messages in this session." }
                }
                showFilesTouched(touched)
                addInBatches(rendered, 0)
            }, ModalityState.any())
        }
    }

    private fun blocksFor(entry: TranscriptEntry): List<MarkdownBlock> =
        if (entry.kind == EntryKind.USER || entry.kind == EntryKind.ASSISTANT) Markdown.parse(entry.text) else emptyList()

    /**
     * Rows are added a batch at a time.
     *
     * Sessions here run to hundreds of messages. Building them all in one pass holds the UI thread
     * for the whole job; handing the remainder back to the event queue lets the transcript appear
     * at once and stay scrollable while the tail is still arriving.
     */
    private fun addInBatches(rendered: List<RenderedEntry>, from: Int) {
        val until = minOf(from + RENDER_BATCH, rendered.size)
        for (index in from until until) appendEntry(rendered[index])
        messages.revalidate()
        messages.repaint()
        if (until < rendered.size) {
            ApplicationManager.getApplication().invokeLater({ addInBatches(rendered, until) }, ModalityState.any())
        } else {
            finishInitialLoad()
        }
    }

    private fun finishInitialLoad() {
        if (disposed) return
        loaded = true
        inputBar.setHistory(userPrompts.toList())
        showSessionFacts()
        if (searchField.text.isNotBlank()) applySearch()
        scrollToBottom()
        poller = AppExecutorUtil.getAppScheduledExecutorService()
            .scheduleWithFixedDelay({ pollOnce() }, POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS)
    }

    /**
     * Reads what has been appended since last time and hands it to the UI thread.
     *
     * Enqueued from inside the lock: two callers polling at once must reach the UI thread in the
     * order they read the file, or a message could be shown before the one it answers.
     */
    private fun pollOnce() {
        if (disposed || !loaded) return
        if (!isShowing && chat?.isAlive != true) return
        try {
            synchronized(tail) {
                val update = tail.poll() ?: return
                val rendered = update.entries.map { RenderedEntry(it, blocksFor(it)) }
                ApplicationManager.getApplication().invokeLater({ applyUpdate(update, rendered) }, ModalityState.any())
            }
        } catch (throwable: Throwable) {
            LOG.warn("Could not follow transcript ${session.transcriptPath}", throwable)
        }
    }

    private fun pollNowInBackground() {
        AppExecutorUtil.getAppExecutorService().execute { pollOnce() }
    }

    private fun applyUpdate(update: TailUpdate, rendered: List<RenderedEntry>) {
        if (disposed) return
        if (update.restarted) resetRows()
        rendered.forEach(::appendEntry)
        mergeMeta(update)
        inputBar.setHistory(userPrompts.toList())
        showSessionFacts()
        if (turnsInFlight == 0) clearPendingPrompts()
        if (rendered.isNotEmpty()) notePossibleExternalWriter()
        afterAppend()
        if (searchField.text.isNotBlank() && rendered.isNotEmpty()) applySearch()
    }

    private fun mergeMeta(update: TailUpdate) {
        meta = meta.mergedWith(update.meta)
    }

    private fun showSessionFacts() {
        inputBar.setMeta(meta, session.gitBranch)
        inputBar.setActivity(toolCalls, firstEntryMillis, session.projectPath)
    }

    private fun resetRows() {
        messages.removeAll()
        searchableRows.clear()
        toolRows.clear()
        missingToolsNoted.clear()
        transients.clear()
        permissionCards.clear()
        questionCards.clear()
        pendingPrompts.clear()
        userPrompts.clear()
        toolCalls = 0
        firstEntryMillis = null
        liveCard = null
        activityGroup = null
        turnFooter = null
        turnStartMillis = null
        turnEndMillis = null
        placeholder = null
    }

    private fun afterAppend() {
        messages.revalidate()
        messages.repaint()
        if (loaded && stickToBottom) scrollToBottom()
    }

    // -- committed rows: what the transcript file says ------------------------------------

    private fun appendEntry(rendered: RenderedEntry) {
        placeholder?.let {
            messages.remove(it)
            placeholder = null
        }
        val entry = rendered.entry
        if (firstEntryMillis == null) firstEntryMillis = entry.timestampMillis
        if (entry.kind == EntryKind.TOOL_USE && !entry.isShellCommand) toolCalls++
        if (entry.kind == EntryKind.TOOL_USE && entry.isShellCommand) {
            activityGroup = null
            turnFooter = null
        }
        when (entry.kind) {
            EntryKind.USER -> addUserMessage(rendered)
            EntryKind.ASSISTANT -> {
                activityGroup = null
                addRow(MessageCard(entry, rendered.blocks))
            }

            EntryKind.COMMAND_OUTPUT -> {
                activityGroup = null
                addRow(CommandOutputRow(entry.text))
            }

            EntryKind.THINKING -> addActivity(ThinkingRow(entry))
            EntryKind.TOOL_USE -> {
                val row = ToolRow(entry)
                entry.toolUseId?.let { toolRows[it] = row }
                addActivity(row)
            }

            EntryKind.TOOL_RESULT -> {
                val row = entry.toolUseId?.let { toolRows[it] }
                if (row != null) {
                    row.attachResult(entry)
                } else {
                    addActivity(ToolRow(TranscriptEntry(EntryKind.TOOL_USE, "Result", toolName = "Result")).also { it.attachResult(entry) })
                }
                if (loaded) noteMissingTool(entry)
                entry.toolUseId?.let(::dropQuestionCard)
            }
        }
        if (entry.kind != EntryKind.USER && !entry.isShellCommand) {
            entry.timestampMillis?.let { turnEndMillis = it }
            updateWorkedFooter()
            if (liveCard != null) clearLive()
        }
    }

    private fun addUserMessage(rendered: RenderedEntry) {
        val entry = rendered.entry
        if (entry.text.startsWith(INTERRUPT_PREFIX)) {
            addRow(NoteRow("Interrupted"))
            return
        }
        removePendingPromptMatching(entry.text)
        activityGroup = null
        turnFooter = null
        turnStartMillis = entry.timestampMillis
        turnEndMillis = null
        if (entry.text.isNotBlank()) userPrompts.add(entry.text)
        addRow(MessageCard(entry, rendered.blocks))
    }

    private fun addRow(row: JComponent) {
        insertCommitted(row)
        (row as? SearchableRow)?.let(searchableRows::add)
    }

    private fun addActivity(row: ExpandableRow) {
        val group = activityGroup ?: ActivityGroup().also {
            activityGroup = it
            insertCommitted(it)
        }
        group.addRow(row)
        searchableRows.add(row)
    }

    /** New rows go in front of the footer and the on-screen-only rows, which stay last. */
    private fun insertCommitted(component: JComponent) {
        val footerCount = if (turnFooter?.parent === messages) 1 else 0
        messages.add(component, messages.componentCount - transients.size - footerCount)
    }

    private fun updateWorkedFooter() {
        val start = turnStartMillis ?: return
        val end = turnEndMillis ?: return
        if (end - start < MIN_WORKED_MILLIS) return
        val footer = turnFooter ?: WorkedRow().also {
            turnFooter = it
            messages.add(it, messages.componentCount - transients.size)
        }
        footer.show(end - start, end)
    }

    // -- on-screen-only rows ----------------------------------------------------------------

    private fun addTransient(component: JComponent) {
        messages.add(component)
        transients.add(component)
        afterAppend()
    }

    private fun removeTransient(component: JComponent) {
        messages.remove(component)
        transients.remove(component)
        afterAppend()
    }

    private fun addPendingPrompt(text: String, attachments: List<ChatAttachment>) {
        val pictures = attachments.filterIsInstance<ChatAttachment.Picture>().map { EntryImage(it.mediaType, it.preview) }
        val entry = TranscriptEntry(EntryKind.USER, text, timestampMillis = System.currentTimeMillis(), images = pictures)
        val card = MessageCard(entry, Markdown.parse(text))
        pendingPrompts.addLast(PendingPrompt(text, card))
        addTransient(card)
    }

    /** Every early copy of this message goes, so a send that was interrupted before it was saved cannot leave a twin behind. */
    private fun removePendingPromptMatching(text: String) {
        pendingPrompts.filter { it.text == text.trim() }.forEach { match ->
            pendingPrompts.remove(match)
            removeTransient(match.card)
        }
    }

    private fun clearPendingPrompts() {
        pendingPrompts.toList().forEach { removeTransient(it.card) }
        pendingPrompts.clear()
    }

    private fun onLiveText(text: String) {
        liveText = text
        if (!liveTimer.isRunning) liveTimer.start()
    }

    private fun renderLive() {
        if (liveText.isBlank()) {
            clearLive()
            return
        }
        val card = liveCard ?: LiveReplyCard().also {
            liveCard = it
            addTransient(it)
        }
        card.showText(liveText)
        afterAppend()
    }

    private fun clearLive() {
        liveText = ""
        liveTimer.stop()
        liveCard?.let(::removeTransient)
        liveCard = null
    }

    private fun addNote(text: String, tone: Color?) {
        addRow(NoteRow(text, tone))
        afterAppend()
    }

    /**
     * This box runs Claude Code without a terminal, so a few tools do not exist here (connectors that
     * need signing in). Claude is told so, but it does not always say it, so the first failed call to
     * each such tool gets a note with the way out, whatever Claude replies.
     */
    private fun noteMissingTool(result: TranscriptEntry) {
        if (!result.isError) return
        val toolName = MISSING_TOOL.find(result.text)?.groupValues?.get(1) ?: return
        if (!missingToolsNoted.add(toolName)) return
        val text = "$toolName is not available in this panel. Some tools, such as connectors that need " +
            "signing in, only work in a terminal session. Open this conversation in a terminal to use it."
        addRow(NoteRow(text, Ui.ACCENT, openInTerminalButton()))
        afterAppend()
    }

    private fun openInTerminalButton() = JButton("Open in Terminal", AllIcons.Actions.Execute).apply {
        toolTipText = "Resume in a new Terminal tab (claude --resume ${session.sessionId})"
        isFocusable = false
        addActionListener { SessionResumer.resume(project, session) }
    }

    // -- talking to Claude ------------------------------------------------------------------

    private fun sendPrompt(text: String, attachments: List<ChatAttachment>) {
        val process = ensureChat() ?: return
        lastOwnActivityMillis = System.currentTimeMillis()
        stopRequested = false
        addPendingPrompt(ChatAttachments.promptText(text, attachments), attachments)
        markRunning()
        currentActivity = null
        refreshRunning()
        stickAndScrollToBottom()
        process.send(ChatAttachments.contentOf(text, attachments))
    }

    /**
     * The running process, or a new one if the options changed since it started and it is idle.
     * Model, effort and permission mode are start-up flags, so changing one means a fresh process,
     * which resumes the same session from its file; while a turn is running it would cut that turn
     * off, so the change waits for the next idle moment.
     */
    private fun ensureChat(): ClaudeChatProcess? {
        val wanted = inputBar.options
        chat?.let { current ->
            if (current.isAlive && (current.options == wanted || turnsInFlight > 0)) return current
            current.close()
            chat = null
        }
        return try {
            ClaudeChatProcess(session, wanted, ChatEvents()).also {
                it.start()
                chat = it
            }
        } catch (exception: Exception) {
            LOG.warn("Could not start Claude for session ${session.sessionId}", exception)
            addNote("Could not start Claude at ${ClaudeBinaryLocator.resolve()}: ${exception.message}", Ui.BAD)
            null
        }
    }

    private fun markRunning() {
        turnsInFlight++
        runningSinceMillis = runningSinceMillis ?: System.currentTimeMillis()
        workingTimer.start()
    }

    private fun stopTurn() {
        stopRequested = true
        currentActivity = "Stopping"
        refreshRunning()
        chat?.interrupt()
    }

    private fun refreshRunning() {
        val waiting = permissionCards.isNotEmpty()
        val running = turnsInFlight > 0
        if (!running) {
            workingTimer.stop()
            runningSinceMillis = null
        }
        val seconds = runningSinceMillis?.let { (System.currentTimeMillis() - it) / 1000 } ?: 0
        val clock = "%d:%02d".format(seconds / 60, seconds % 60)
        val status = when {
            !running -> null
            waiting -> "Waiting for your ${if (permissionCards.any { it is QuestionCard }) "answer" else "approval"}  ·  $clock"
            else -> "${currentActivity ?: "Working"}  ·  $clock"
        }
        inputBar.setRunning(running, status)
    }

    private fun onEdt(action: () -> Unit) {
        ApplicationManager.getApplication().invokeLater({ if (!disposed) action() }, ModalityState.any())
    }

    private fun finishTurn(failure: String?) {
        lastOwnActivityMillis = System.currentTimeMillis()
        turnsInFlight = 0
        currentActivity = null
        clearLive()
        if (stopRequested) {
            stopRequested = false
            clearPendingPrompts()
        } else {
            failure?.let { addNote("Claude reported an error: $it", Ui.BAD) }
        }
        questionCards.values.toList().forEach { dismissPermission(it) }
        refreshRunning()
        pollNowInBackground()
    }

    private fun handleExit(exitCode: Int, errorTail: String) {
        chat = null
        turnsInFlight = 0
        currentActivity = null
        clearLive()
        permissionCards.toList().forEach { dismissPermission(it) }
        refreshRunning()
        val detail = errorTail.takeIf { it.isNotBlank() }?.let { "\n$it" }.orEmpty()
        addNote("Claude stopped unexpectedly (exit code $exitCode) for session ${session.sessionId}.$detail", Ui.BAD)
    }

    private fun showPermission(request: PermissionRequest) {
        lastOwnActivityMillis = System.currentTimeMillis()
        if (request.toolName == "AskUserQuestion") {
            showQuestion(request)
            return
        }
        lateinit var card: PermissionCard
        card = PermissionCard(
            request,
            onAllow = { remember ->
                chat?.allow(request, remember)
                dismissPermission(card)
            },
            onDeny = {
                chat?.deny(request, "Denied by the user in the Claude Sessions panel.")
                dismissPermission(card)
            },
        )
        showWaitingCard(card)
    }

    /**
     * Claude's question, shown the moment Claude writes it. Claude Code asks whether the question may
     * be put to you a little later, or not at all when a hook answers it first (a notch app showing
     * the same question): this card is there either way, and [showQuestion] connects it to the
     * request if one comes. If the question is answered elsewhere, its result in the transcript
     * takes the card away ([dropQuestionCard]).
     */
    private fun showAskedQuestion(toolUseId: String, input: JsonObject) {
        if (questionCards.containsKey(toolUseId)) return
        val questions = askedQuestionsOf(input)
        if (questions.isEmpty()) return
        val card = QuestionCard(questions)
        questionCards[toolUseId] = card
        showWaitingCard(card)
    }

    /**
     * Claude Code is now waiting for the answer to a question. If it is not shaped like a picker (no
     * readable question) it is refused with a note, and Claude asks in plain text instead.
     */
    private fun showQuestion(request: PermissionRequest) {
        val questions = askedQuestionsOf(request.input)
        if (questions.isEmpty()) {
            chat?.deny(request, "That question could not be shown in the Claude Sessions panel. Ask it in plain text instead.")
            addNote("Claude asked a question this view could not read (${request.input.toString().take(MAX_NOTE_VALUE)}). Reply in plain text, or open the session in the Terminal.", Ui.ATTENTION)
            return
        }
        val shown = request.toolUseId?.let { questionCards[it] }
        if (shown != null) {
            connectQuestion(shown, request)
            return
        }
        val card = QuestionCard(questions)
        connectQuestion(card, request)
        request.toolUseId?.let { questionCards[it] = card }
        showWaitingCard(card)
    }

    private fun connectQuestion(card: QuestionCard, request: PermissionRequest) {
        card.bind(
            onAnswer = { answers ->
                chat?.answer(request, answers)
                dismissPermission(card)
            },
            onSkip = {
                chat?.allow(request, false)
                dismissPermission(card)
            },
        )
        refreshRunning()
    }

    /** The question was dealt with without the panel (answered in a notch app, say): its card has nothing left to ask. */
    private fun dropQuestionCard(toolUseId: String) {
        questionCards[toolUseId]?.let { dismissPermission(it) }
    }

    private fun showWaitingCard(card: JComponent) {
        permissionCards.add(card)
        addTransient(card)
        refreshRunning()
        stickAndScrollToBottom()
    }

    private fun dismissPermission(card: JComponent) {
        permissionCards.remove(card)
        questionCards.values.remove(card)
        removeTransient(card)
        refreshRunning()
    }

    private inner class ChatEvents : ChatListener {
        override fun onTextSoFar(text: String) = onEdt { onLiveText(text) }

        override fun onStatus(status: String?) = onEdt {
            if (status != null && turnsInFlight == 0) markRunning()
            currentActivity = status
            refreshRunning()
        }

        override fun onPromptSuggestion(text: String) = onEdt {
            if (turnsInFlight == 0) inputBar.setSuggestion(text)
        }

        override fun onBlockCommitted() = pollNowInBackground()

        override fun onPermissionRequest(request: PermissionRequest) = onEdt { showPermission(request) }

        override fun onQuestionAsked(toolUseId: String, input: JsonObject) = onEdt { showAskedQuestion(toolUseId, input) }

        override fun onTurnFinished(failure: String?) = onEdt { finishTurn(failure) }

        override fun onExit(exitCode: Int, errorTail: String) = onEdt { handleExit(exitCode, errorTail) }

        override fun onRateLimits(limits: RateLimits) {
            RateLimitCache.update(limits)
            onEdt { inputBar.refreshStatus() }
        }

        override fun onContextWindow(model: String, tokens: Long) {
            ContextWindows.remember(model, tokens)
            onEdt { inputBar.refreshStatus() }
        }
    }

    // -- another window writing to the same file ----------------------------------------------

    /**
     * New lines arriving that this tab did not cause mean something else is writing the session.
     * Two writers to one file interleave their histories, so the box is disabled until it goes
     * quiet, with a way past that for a person who knows the other one is idle.
     */
    private fun notePossibleExternalWriter() {
        val now = System.currentTimeMillis()
        val ours = chat?.isAlive == true && turnsInFlight > 0 || now - lastOwnActivityMillis < OWN_ACTIVITY_GRACE_MILLIS
        if (ours || blockOverridden) return
        externalUntilMillis = now + EXTERNAL_ACTIVITY_MILLIS
        inputBar.setBlocked("Active in another window. Replying here could mix the two conversations up.")
        externalTimer.restart()
    }

    private fun expireExternalBlock() {
        if (System.currentTimeMillis() < externalUntilMillis) return
        externalTimer.stop()
        blockOverridden = false
        inputBar.setBlocked(null)
    }

    // -- files touched and search -------------------------------------------------------------

    private fun showFilesTouched(paths: List<String>) {
        filesTouched = paths
        if (paths.isEmpty()) return
        filesTouchedButton.text = "Files touched (${paths.size})"
        filesTouchedButton.isVisible = true
        filesTouchedButton.revalidate()
        revalidate()
        repaint()
    }

    /**
     * The full list as a searchable dropdown. Choosing an entry copies its path — the list is
     * something to act on, so it belongs behind a click rather than a tooltip that vanishes when
     * you reach for it, and truncating to the first few files hid the rest entirely.
     */
    private fun showFilesTouchedPopup() {
        if (filesTouched.isEmpty()) return

        JBPopupFactory.getInstance()
            .createPopupChooserBuilder(filesTouched)
            .setTitle("Files touched (${filesTouched.size})")
            .setRenderer(FilePathRenderer())
            .setNamerForFiltering { it }
            .setSelectionMode(ListSelectionModel.MULTIPLE_INTERVAL_SELECTION)
            .setItemsChosenCallback { chosen ->
                if (chosen.isEmpty()) return@setItemsChosenCallback
                CopyPasteManager.getInstance()
                    .setContents(StringSelection(chosen.joinToString(System.lineSeparator())))
            }
            .setAdText("Enter copies the path · type to filter · ⌘-click for several")
            .setMovable(true)
            .setResizable(true)
            .createPopup()
            .showUnderneathOf(filesTouchedButton)
    }

    private fun applySearch() {
        val query = searchField.text.trim()
        val found = if (query.isEmpty()) {
            emptyList()
        } else {
            searchableRows.filter { row -> row.searchText.contains(query, ignoreCase = true) }
        }
        val hits = found.toHashSet()
        searchableRows.forEach { row ->
            val isHit = row in hits
            row.markMatch(isHit)
            row.showQuery(if (isHit) query else "")
        }

        matches = found
        currentMatch = -1
        updateMatchLabel()
        if (found.isNotEmpty()) step(1)
    }

    private fun step(direction: Int) {
        if (matches.isEmpty()) return
        currentMatch = if (currentMatch < 0) {
            if (direction > 0) 0 else matches.size - 1
        } else {
            (currentMatch + direction + matches.size) % matches.size
        }
        val row = matches[currentMatch] as JComponent
        row.scrollRectToVisible(Rectangle(0, 0, row.width, row.height))
        updateMatchLabel()
    }

    private fun updateMatchLabel() {
        val query = searchField.text.trim()
        matchLabel.text = when {
            query.isEmpty() -> ""
            matches.isEmpty() -> "No matches"
            currentMatch < 0 -> "${matches.size} found"
            else -> "${currentMatch + 1} of ${matches.size}"
        }
        val navigable = matches.size > 1
        previousChip.isVisible = navigable
        nextChip.isVisible = navigable
    }
}

/**
 * The message column.
 *
 * [getScrollableTracksViewportWidth] is the load-bearing part: it pins the column to the
 * viewport's width. Without it the column takes its width from its widest child, so one long
 * unbroken line in a code block widens the whole transcript and every paragraph re-wraps to
 * that width instead of to the window.
 */
private class MessageColumn : JBPanel<MessageColumn>(VerticalLayout(JBUI.scale(14))), Scrollable {

    init {
        border = JBUI.Borders.empty(14, 18)
        isOpaque = false
    }

    override fun getPreferredScrollableViewportSize(): Dimension = preferredSize

    override fun getScrollableUnitIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        JBUI.scale(16)

    override fun getScrollableBlockIncrement(visibleRect: Rectangle, orientation: Int, direction: Int): Int =
        visibleRect.height

    override fun getScrollableTracksViewportWidth(): Boolean = true

    override fun getScrollableTracksViewportHeight(): Boolean = false
}

/** File name first, its directory after it in grey — the name is what identifies the row. */
private class FilePathRenderer : ColoredListCellRenderer<String>() {

    override fun customizeCellRenderer(
        list: JList<out String>,
        value: String,
        index: Int,
        selected: Boolean,
        hasFocus: Boolean,
    ) {
        icon = AllIcons.FileTypes.Any_type
        append(value.substringAfterLast('/'), SimpleTextAttributes.REGULAR_ATTRIBUTES)
        val directory = value.substringBeforeLast('/', "")
        if (directory.isNotEmpty()) {
            append("  $directory", SimpleTextAttributes.GRAYED_SMALL_ATTRIBUTES)
        }
    }
}
