package com.mahadi.claudesessions.ui

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.mahadi.claudesessions.PermissionRequest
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
        val bar = ChatInputBar(object : ChatInputBar.Listener {
            override fun onSend(text: String) {}

            override fun onStop() {}

            override fun onOverrideBlock() {}
        })
        bar.setMeta(TranscriptMeta(model = "claude-sonnet-5-5", permissionMode = "acceptEdits", effort = "xhigh", contextTokens = 184_200), "feature/PROJ-1234-retry-fix")
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 900, 140, "input-idle")

        bar.setRunning(true, "Running Bash  ·  0:42")
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 900, 140, "input-running")

        bar.setRunning(false, null)
        bar.setBlocked("Active in another window. Replying here could mix the two conversations up.")
        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 900, 140, "input-blocked")

        SnapshotSupport.render(JPanel(java.awt.BorderLayout()).apply { add(bar, java.awt.BorderLayout.SOUTH) }, 420, 160, "input-narrow")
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
