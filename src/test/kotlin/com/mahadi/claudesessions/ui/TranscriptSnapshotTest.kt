package com.mahadi.claudesessions.ui

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.mahadi.claudesessions.ContextWindows
import com.mahadi.claudesessions.PermissionRequest
import com.mahadi.claudesessions.RateLimitCache
import com.mahadi.claudesessions.RateLimits
import com.mahadi.claudesessions.RateWindow
import com.mahadi.claudesessions.TranscriptFixtures
import com.mahadi.claudesessions.TranscriptMeta
import java.awt.Component
import java.awt.Container
import java.nio.file.Files
import javax.swing.JPanel

/**
 * Renders the transcript view in each of its states to `build/snapshots`, checks how a session is
 * put together, and times a very large one.
 */
class TranscriptSnapshotTest : BasePlatformTestCase() {

    override fun setUp() {
        super.setUp()
        Motion.enabled = false
    }

    override fun tearDown() {
        try {
            Motion.enabled = true
        } finally {
            super.tearDown()
        }
    }

    fun testAPictureHalfScrolledOutOfViewIsNotDrawnOutsideIt() {
        val picture = java.awt.image.BufferedImage(160, 100, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
            createGraphics().apply {
                color = java.awt.Color.RED
                fillRect(0, 0, 160, 100)
                dispose()
            }
        }
        val thumb = ImageThumb(com.mahadi.claudesessions.EntryImage("image/png", picture))
        thumb.size = thumb.preferredSize
        val canvas = java.awt.image.BufferedImage(thumb.width, thumb.height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = canvas.createGraphics()
        // The scroll pane hands over only the visible top half, as when the rest is under the reply box.
        graphics.clipRect(0, 0, thumb.width, thumb.height / 2)
        thumb.paint(graphics)
        graphics.dispose()

        assertTrue("the visible half is drawn", canvas.getRGB(thumb.width / 2, thumb.height / 4) != 0)
        assertEquals("nothing is drawn past the edge the scroll pane gave it", 0, canvas.getRGB(thumb.width / 2, thumb.height * 3 / 4))
    }

    fun testASessionIsGroupedIntoTurns() {
        val turns = 5
        val view = openView(turns)

        assertEquals("one card for each message a person reads", turns * 2, all(view, MessageCard::class.java).size)
        assertEquals("one quiet block of tool calls per turn", turns, all(view, ActivityGroup::class.java).size)
        assertEquals("a tool call and a thought per call, not a card each", turns * 3, all(view, ExpandableRow::class.java).size)
        assertEquals("a Worked for line under every turn that took a while", turns, all(view, WorkedRow::class.java).count { it.isVisible })
    }

    fun testConversationSnapshots() {
        val view = openView(3)
        SnapshotSupport.render(view, 1000, 900, "transcript-wide")
        SnapshotSupport.render(view, 520, 900, "transcript-narrow")

        all(view, ToolRow::class.java).filter { it.entry.edits.isNotEmpty() }.take(1).forEach { it.toggle() }
        all(view, ThinkingRow::class.java).take(1).forEach { it.toggle() }
        val target = SnapshotSupport.render(view, 1000, 900, "transcript-expanded")
        assertTrue("Snapshot was not written to $target", target.toFile().length() > 1000)
    }

    fun testAMessageShowsCopyOnlyUnderThePointerAndKeepsItsRoom() {
        val view = openView(1)
        val card = all(view, MessageCard::class.java).first()
        val headerCopy = all(card, CopyChip::class.java).first()

        assertFalse("Copy is hidden until the pointer is over the message", headerCopy.isVisible)
        assertTrue(
            "its room is kept, so the header does not move when it shows",
            headerCopy.parent.preferredSize.width >= headerCopy.preferredSize.width,
        )
    }

    fun testTheConversationStaysOnItsLastRowWhenTheReplyBoxGrows() {
        val directory = Files.createTempDirectory("transcript-grow")
        val view = TranscriptView(project, TranscriptFixtures.writeSession(directory, 12))
        view.setSize(1000, 700)
        PlatformTestUtil.waitWithEventsDispatching("Transcript did not finish loading", { view.isLoaded }, 120)
        val scrollPane = TranscriptView::class.java.getDeclaredField("scrollPane").apply { isAccessible = true }.get(view) as javax.swing.JScrollPane
        val bar = scrollPane.verticalScrollBar
        fun hiddenBelow() = bar.maximum - (bar.value + bar.visibleAmount)

        // Laid out for real, and at the end of the conversation, which is where a reader is.
        SnapshotSupport.render(view, 1000, 700, "transcript-grow-before")
        TranscriptView::class.java.getDeclaredMethod("stickAndScrollToBottom").apply { isAccessible = true }.invoke(view)
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertTrue("laid out, the conversation has a visible part", bar.visibleAmount > 0)
        assertTrue("the conversation starts at its end, but ${hiddenBelow()} px are below", hiddenBelow() <= 2)

        // A taller reply box (a long message, a pasted picture) leaves the conversation less room.
        SnapshotSupport.render(view, 1000, 480, "transcript-grow-after")
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()

        assertTrue("the last rows are under the reply box, ${hiddenBelow()} px below the visible part", hiddenBelow() <= 2)
    }

    fun testJumpPillSitsAtTheBottomOfTheConversation() {
        val view = openView(3)
        val pill = all(view, JumpToLatestPill::class.java).single()
        pill.setShown(true)
        SnapshotSupport.render(view, 1000, 900, "transcript-with-pill")

        val pillBottom = javax.swing.SwingUtilities.convertPoint(pill, 0, pill.height, view).y
        val conversationBottom = javax.swing.SwingUtilities.convertPoint(pill.parent, 0, pill.parent.height, view).y
        assertTrue("pill bottom $pillBottom should be near the conversation bottom $conversationBottom", conversationBottom - pillBottom < 60)
        assertTrue("the pill should be narrower than the conversation, not stretched across it", pill.width < view.width / 2)
    }

    fun testInputBarStates() {
        val now = System.currentTimeMillis()
        ContextWindows.remember("claude-sonnet-5-5", 1_000_000)
        RateLimitCache.update(RateLimits(RateWindow(0.29, now / 1000 + 53 * 60), RateWindow(0.47, now / 1000 + 28 * 3600)))

        val bar = ChatInputBar(object : ChatInputBar.Listener {
            override fun onSend(text: String, attachments: List<com.mahadi.claudesessions.ChatAttachment>) {}

            override fun onStop() {}

            override fun onOverrideBlock() {}
        })
        bar.setMeta(TranscriptMeta(model = "claude-sonnet-5-5", permissionMode = "acceptEdits", effort = "xhigh", contextTokens = 353_000), "feature/PROJ-1234-retry-fix")
        bar.setActivity(232, now - 82 * 60_000L, System.getProperty("user.home") + "/Documents/claude-session-browser")
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 900, 170, "input-idle")

        bar.setRunning(true, "Running Bash  ·  0:42")
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 900, 170, "input-running")

        bar.setRunning(false, null)
        bar.setBlocked("Active in another window. Replying here could mix the two conversations up.")
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 900, 170, "input-blocked")

        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 420, 190, "input-narrow")
    }

    fun testShellCommandsAndImagesAreShownForWhatTheyAre() {
        val image = java.awt.image.BufferedImage(240, 150, java.awt.image.BufferedImage.TYPE_INT_RGB).apply {
            val canvas = createGraphics()
            canvas.paint = java.awt.GradientPaint(0f, 0f, java.awt.Color(60, 120, 220), 240f, 150f, java.awt.Color(230, 90, 120))
            canvas.fillRect(0, 0, 240, 150)
            canvas.dispose()
        }
        val encoded = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(image, "png", it) }.toByteArray()
        val lines = listOf(
            """{"type":"user","uuid":"a1","timestamp":"2026-03-04T09:00:00Z","message":{"role":"user","content":"Here is the design I mean."}}""",
            """{"type":"user","uuid":"a2","timestamp":"2026-03-04T09:00:05Z","message":{"role":"user","content":[{"type":"image","source":{"type":"base64","media_type":"image/png","data":"${java.util.Base64.getEncoder().encodeToString(encoded)}"}},{"type":"text","text":"Can you match this look?"}]}}""",
            """{"type":"user","uuid":"b1","timestamp":"2026-03-04T09:01:00Z","message":{"role":"user","content":"<bash-input> cd /work/app && git push origin main</bash-input>"}}""",
            """{"type":"user","uuid":"b2","parentUuid":"b1","timestamp":"2026-03-04T09:01:02Z","message":{"role":"user","content":"<bash-stdout>To github.com:acme/app.git\n   adc2170..ed02440  main -&gt; main</bash-stdout><bash-stderr></bash-stderr>"}}""",
        )
        val session = TranscriptFixtures.rawSession(Files.createTempDirectory("transcript-shell"), lines)
        val view = TranscriptView(project, session)
        view.setSize(1000, 900)
        PlatformTestUtil.waitWithEventsDispatching("Transcript did not finish loading", { view.isLoaded }, 120)

        val cards = all(view, MessageCard::class.java)
        assertEquals("two messages from the person, and the shell command is not one of them", 2, cards.size)
        assertTrue(cards.none { it.entry.text.contains("<bash") })
        assertEquals(1, all(view, ImageThumb::class.java).size)
        assertTrue("a command you ran yourself is not time Claude worked", all(view, WorkedRow::class.java).none { it.isVisible })
        val shell = all(view, ToolRow::class.java).single()
        assertEquals("Bash", shell.entry.toolName)
        shell.toggle()
        SnapshotSupport.render(view, 1000, 900, "transcript-shell-and-image")
    }

    fun testAPastedImageShowsAsAChipInTheOpenTranscript() {
        val lines = listOf("""{"type":"user","uuid":"a1","timestamp":"2026-03-04T09:00:00Z","message":{"role":"user","content":"Hello."}}""")
        val session = TranscriptFixtures.rawSession(Files.createTempDirectory("transcript-paste"), lines)
        val view = TranscriptView(project, session)
        view.setSize(1000, 700)
        PlatformTestUtil.waitWithEventsDispatching("Transcript did not finish loading", { view.isLoaded }, 120)
        val bar = TranscriptView::class.java.getDeclaredField("inputBar").apply { isAccessible = true }.get(view) as ChatInputBar
        val area = bar.inputComponent as javax.swing.JTextArea
        val clipboard = object : java.awt.datatransfer.Transferable {
            override fun getTransferDataFlavors() = arrayOf(java.awt.datatransfer.DataFlavor.imageFlavor)

            override fun isDataFlavorSupported(flavor: java.awt.datatransfer.DataFlavor) = flavor == java.awt.datatransfer.DataFlavor.imageFlavor

            override fun getTransferData(flavor: java.awt.datatransfer.DataFlavor): Any = java.awt.image.BufferedImage(251, 107, java.awt.image.BufferedImage.TYPE_INT_RGB)
        }

        assertTrue(area.transferHandler.importData(javax.swing.TransferHandler.TransferSupport(area, clipboard)))
        SnapshotSupport.render(view, 1000, 700, "transcript-pasted-image")

        val chip = all(view, AttachmentChip::class.java).single()
        assertTrue("the chip needs room on screen, got ${chip.width}x${chip.height}", chip.width > 0 && chip.height > 0)
    }

    fun testLiveAndPermissionCards() {
        val input = JsonObject().apply {
            addProperty("file_path", "/work/app/src/Retry.kt")
            addProperty("old_string", "val delay = 500L * (1L shl attempts)")
            addProperty("new_string", "val delay = minOf(30_000L, 500L * (1L shl attempts))")
        }
        val suggestion = JsonObject().apply {
            addProperty("type", "setMode")
            addProperty("mode", "acceptEdits")
        }
        val request = PermissionRequest("req-1", "Edit", "Edit", null, input, JsonArray().apply { add(suggestion) })

        val column = JPanel(com.intellij.ui.components.panels.VerticalLayout(8)).apply {
            border = com.intellij.util.ui.JBUI.Borders.empty(14, 18)
            add(MessageCard(com.mahadi.claudesessions.TranscriptEntry(com.mahadi.claudesessions.EntryKind.USER, "Cap the retry delay at 30 seconds."), emptyList()))
            add(LiveReplyCard().apply { showText("I'll cap the delay with `minOf`, then run the **tests**.\n\n```kotlin\nval delay = 30_000L\n") })
            add(PermissionCard(request, onAllow = {}, onDeny = {}))
            add(NoteRow("Interrupted"))
        }
        val target = SnapshotSupport.render(column, 800, 520, "live-and-permission")
        assertTrue("Snapshot was not written to $target", target.toFile().length() > 1000)
    }

    fun testMissingToolNoteSnapshot() {
        val text = "mcp__claude_ai_Slack__slack_send_message is not available in this panel. Some tools, such as connectors that " +
            "need signing in, only work in a terminal session. Open this conversation in a terminal to use it."
        listOf(800 to "wide", 460 to "narrow").forEach { (width, name) ->
            val button = javax.swing.JButton("Open in Terminal", com.intellij.icons.AllIcons.Actions.Execute)
            val column = JPanel(com.intellij.ui.components.panels.VerticalLayout(8)).apply {
                border = com.intellij.util.ui.JBUI.Borders.empty(14, 18)
                add(NoteRow(text, Ui.ACCENT, button))
            }
            val target = SnapshotSupport.render(column, width, 160, "missing-tool-note-$name")
            assertTrue("Snapshot was not written to $target", target.toFile().length() > 500)
        }
    }

    fun testCommandOutputSnapshot() {
        val output = "## Context Usage\n\n**Model:** claude-opus-5-5\n**Tokens:** 41.5k / 400k (10%)\n\n" +
            "| Category | Tokens | Percentage |\n|----------|--------|------------|\n| System prompt | 2.7k | 0.7% |\n| System tools | 1.7k | 0.4% |"
        val column = JPanel(com.intellij.ui.components.panels.VerticalLayout(8)).apply {
            border = com.intellij.util.ui.JBUI.Borders.empty(14, 18)
            add(MessageCard(com.mahadi.claudesessions.TranscriptEntry(com.mahadi.claudesessions.EntryKind.USER, "/context"), emptyList()))
            add(CommandOutputRow(output))
        }
        val target = SnapshotSupport.render(column, 700, 300, "command-output")
        assertTrue("Snapshot was not written to $target", target.toFile().length() > 500)
    }

    fun testJumpPillSnapshot() {
        val pill = JumpToLatestPill {}
        pill.setShown(true)
        val target = SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(pill, java.awt.BorderLayout.CENTER) }, 400, 60, "jump-pill")
        assertTrue("Snapshot was not written to $target", target.toFile().length() > 100)
    }

    fun testLargeSessionTiming() {
        val loadStarted = System.nanoTime()
        val view = openView(turns = 600)
        val loadMillis = (System.nanoTime() - loadStarted) / 1_000_000

        val layoutTimes = listOf(1000, 700, 1000, 560).map { width ->
            val started = System.nanoTime()
            view.setSize(width, 1000)
            SnapshotSupport.layoutRecursively(view)
            (System.nanoTime() - started) / 1_000_000
        }
        println("PERF large session: load=${loadMillis}ms layoutAtWidths(1000,700,1000,560)=${layoutTimes}ms components=${countComponents(view)}")
    }

    private fun openView(turns: Int): TranscriptView {
        val directory = Files.createTempDirectory("transcript-fixture")
        val session = TranscriptFixtures.writeSession(directory, turns)
        val view = TranscriptView(project, session)
        view.setSize(1000, 1500)
        PlatformTestUtil.waitWithEventsDispatching("Transcript did not finish loading", { view.isLoaded }, 120)
        return view
    }

    private fun <T : Component> all(root: Component, type: Class<T>): List<T> {
        val found = ArrayList<T>()
        fun walk(component: Component) {
            if (type.isInstance(component)) found.add(type.cast(component))
            if (component is Container) component.components.forEach(::walk)
        }
        walk(root)
        return found
    }

    private fun countComponents(root: Component): Int =
        1 + ((root as? Container)?.components?.sumOf(::countComponents) ?: 0)
}
