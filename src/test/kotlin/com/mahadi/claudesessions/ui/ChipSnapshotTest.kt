package com.mahadi.claudesessions.ui

import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.JBUI
import java.awt.FlowLayout
import javax.swing.JPanel

/** Proves the snapshot harness works at all: the design-system chips, rendered to a PNG. */
class ChipSnapshotTest : BasePlatformTestCase() {

    fun testChipsRender() {
        val row = JPanel(FlowLayout(FlowLayout.LEFT, JBUI.scale(8), JBUI.scale(8))).apply {
            add(Chip("main"))
            add(ActionChip("Show all 62 lines") {})
            add(DropdownChip("Sonnet") {})
            add(CopyChip("Copy") { "text" })
        }
        val target = SnapshotSupport.render(row, 520, 60, "chips")
        assertTrue("Snapshot was not written to $target", target.toFile().length() > 500)
    }
}
