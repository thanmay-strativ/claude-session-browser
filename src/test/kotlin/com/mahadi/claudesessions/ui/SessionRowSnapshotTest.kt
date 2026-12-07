package com.mahadi.claudesessions.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.mahadi.claudesessions.model.ClaudeSession
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import javax.swing.JTree
import javax.swing.tree.DefaultMutableTreeNode

/** Paints a few list rows, one under another, so the "Active" marker can be looked at in both row states. */
class SessionRowSnapshotTest : BasePlatformTestCase() {

    private fun session(title: String, ageMillis: Long): ClaudeSession = ClaudeSession(
        sessionId = "id-$title",
        title = title,
        firstPrompt = title,
        projectPath = "/work/payments-api",
        projectName = "payments-api",
        encodedDirName = "-work-payments-api",
        transcriptPath = Path.of("/nonexistent/$title.jsonl"),
        lastModifiedMillis = System.currentTimeMillis() - ageMillis,
        messageCount = 42,
        model = "opus",
        gitBranch = "feature/PROJ-1234-retry-fix",
    )

    fun testHoverAndPressFeedback() {
        val renderer = SessionRowRenderer()
        val tree = JTree().apply { setSize(360, 400) }
        val states = listOf(
            "rest" to { renderer.hoveredRow = -1; renderer.resumeHovered = false; renderer.pressedRow = -1 },
            "row hovered" to { renderer.hoveredRow = 1; renderer.resumeHovered = false; renderer.pressedRow = -1 },
            "play disc hovered" to { renderer.hoveredRow = 2; renderer.resumeHovered = true; renderer.pressedRow = -1 },
            "play disc pressed" to { renderer.hoveredRow = 3; renderer.resumeHovered = true; renderer.pressedRow = 3 },
        )

        val rowHeight = 44
        val image = BufferedImage(360, rowHeight * states.size, BufferedImage.TYPE_INT_ARGB)
        val canvas = image.createGraphics()
        try {
            canvas.color = UIUtil.getTreeBackground()
            canvas.fillRect(0, 0, image.width, image.height)
            states.forEachIndexed { index, (_, apply) ->
                apply()
                val component = renderer.getTreeCellRendererComponent(
                    tree, DefaultMutableTreeNode(session("Add tracing to the checkout", 2 * 3_600_000L)), false, false, true, index, false,
                )
                component.setSize(360 - 40, rowHeight)
                val rowCanvas = canvas.create(20, index * rowHeight, 360 - 40, rowHeight)
                try {
                    component.paint(rowCanvas)
                } finally {
                    rowCanvas.dispose()
                }
            }
        } finally {
            canvas.dispose()
        }

        val directory = Path.of("build", "snapshots")
        Files.createDirectories(directory)
        val target = directory.resolve("session-rows-hover.png")
        ImageIO.write(image, "png", target.toFile())
        assertTrue("Snapshot was not written to $target", target.toFile().length() > 500)
    }

    fun testActiveAndIdleRows() {
        val renderer = SessionRowRenderer()
        val tree = JTree().apply { setSize(360, 400) }
        val rows = listOf(
            Triple(session("Fix the retry backoff", 3_000), false, "active"),
            Triple(session("Add tracing to the checkout", 2 * 3_600_000L), false, "idle"),
            Triple(session("Fix the retry backoff", 3_000), true, "active, selected"),
            Triple(session("Add tracing to the checkout", 2 * 3_600_000L), true, "idle, selected"),
        )

        val rowHeight = 44
        val image = BufferedImage(360, rowHeight * rows.size, BufferedImage.TYPE_INT_ARGB)
        val canvas = image.createGraphics()
        try {
            canvas.color = UIUtil.getTreeBackground()
            canvas.fillRect(0, 0, image.width, image.height)
            rows.forEachIndexed { index, (session, selected, _) ->
                val component = renderer.getTreeCellRendererComponent(tree, DefaultMutableTreeNode(session), selected, false, true, index, false)
                component.setSize(360 - 40, rowHeight)
                val rowCanvas = canvas.create(20, index * rowHeight, 360 - 40, rowHeight)
                try {
                    component.paint(rowCanvas)
                } finally {
                    rowCanvas.dispose()
                }
            }
        } finally {
            canvas.dispose()
        }

        val directory = Path.of("build", "snapshots")
        Files.createDirectories(directory)
        val target = directory.resolve("session-rows.png")
        ImageIO.write(image, "png", target.toFile())
        assertTrue("Snapshot was not written to $target", target.toFile().length() > 500)
    }
}
