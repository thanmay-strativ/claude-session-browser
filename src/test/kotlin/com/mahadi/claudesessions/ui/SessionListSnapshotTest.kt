package com.mahadi.claudesessions.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.hover.TreeHoverListener
import com.intellij.ui.tree.ui.DefaultTreeUI
import com.intellij.ui.treeStructure.Tree
import com.intellij.util.ui.JBUI
import com.mahadi.claudesessions.model.ClaudeSession
import java.nio.file.Path
import javax.swing.tree.DefaultMutableTreeNode
import javax.swing.tree.DefaultTreeModel
import javax.swing.tree.TreePath

/** The whole list as the tool window shows it: one project open with its sessions, the rest closed. */
class SessionListSnapshotTest : BasePlatformTestCase() {

    private fun session(title: String, project: String, ageMillis: Long, messages: Int, branch: String?): ClaudeSession = ClaudeSession(
        sessionId = "id-$title",
        title = title,
        firstPrompt = title,
        projectPath = "/work/$project",
        projectName = project,
        encodedDirName = "-work-$project",
        transcriptPath = Path.of("/nonexistent/$title.jsonl"),
        lastModifiedMillis = System.currentTimeMillis() - ageMillis,
        messageCount = messages,
        model = "sonnet",
        gitBranch = branch,
    )

    fun testTheListAsTheToolWindowShowsIt() {
        val minute = 60_000L
        val open = listOf(
            session("Session browser improvement plan", "claude-session-browser", 3_000, 2971, "main"),
            session("Create project artifact with documentation", "claude-session-browser", 26 * 60 * minute, 675, "main"),
            session("Create project documentation artifact with features", "claude-session-browser", 90 * 24 * 60 * minute, 27, "main"),
        )
        val closed = listOf("ixpf-ng" to 32, "mahadi" to 27, "tourbooker" to 520, "projects-tickets-demo" to 1, "tourbooker_front_end" to 6, "ixpf" to 3, "vaylo-handover" to 1, "k8s-go" to 2)

        val root = DefaultMutableTreeNode()
        val openNode = DefaultMutableTreeNode(ProjectGroup("claude-session-browser", "/work/claude-session-browser", open))
        open.forEach { openNode.add(DefaultMutableTreeNode(it)) }
        root.add(openNode)
        for ((name, count) in closed) {
            val sessions = List(count) { index -> session("$name $index", name, index * minute, 10, "main") }
            val node = DefaultMutableTreeNode(ProjectGroup(name, "/work/$name", sessions))
            sessions.take(1).forEach { node.add(DefaultMutableTreeNode(it)) }
            root.add(node)
        }

        val renderer = SessionRowRenderer()
        val tree = Tree(DefaultTreeModel(root)).apply {
            isRootVisible = false
            showsRootHandles = true
            cellRenderer = renderer
            rowHeight = 0
            border = JBUI.Borders.empty(4, 4, 4, 0)
            // The IDE's own tree look, which paints hover and selection; the test look paints neither.
            setUI(DefaultTreeUI())
        }
        TreeHoverListener.DEFAULT.addTo(tree)
        tree.expandPath(TreePath(arrayOf<Any>(root, openNode)))
        tree.setSelectionRow(2)
        val scroll = JBScrollPane(tree)

        SnapshotSupport.render(scroll, 420, 560, "session-list")
        val hoveredRow = 1
        val rowBounds = tree.getRowBounds(hoveredRow)
        // The IDE's event queue feeds this listener; a test has no queue, so it calls it directly.
        TreeHoverListener.DEFAULT.mouseMoved(tree, rowBounds.centerX.toInt(), rowBounds.centerY.toInt())
        assertEquals(hoveredRow, TreeHoverListener.getHoveredRow(tree))
        renderer.hoveredRow = hoveredRow
        SnapshotSupport.render(scroll, 420, 560, "session-list-hover")
    }
}
