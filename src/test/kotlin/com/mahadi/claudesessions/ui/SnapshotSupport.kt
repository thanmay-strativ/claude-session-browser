package com.mahadi.claudesessions.ui

import com.intellij.util.ui.UIUtil
import java.awt.Component
import java.awt.Container
import java.awt.Dimension
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * Renders a Swing component to a PNG without a window, so a layout can be looked at instead of
 * reasoned about. Output lands in `build/snapshots`, which is ignored by git.
 */
internal object SnapshotSupport {

    private val outputDirectory: Path = Path.of("build", "snapshots")

    /**
     * A wrapped paragraph's height depends on the width its parent gave it, and a parent lays out
     * before it has done so. Swing settles this by validating again; so does this.
     */
    private const val LAYOUT_PASSES = 4

    fun render(component: Component, width: Int, height: Int, name: String): Path {
        component.size = Dimension(width, height)
        repeat(LAYOUT_PASSES) { layoutRecursively(component) }
        val image = UIUtil.createImage(component, width, height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = UIUtil.getPanelBackground()
            graphics.fillRect(0, 0, width, height)
            component.paint(graphics)
        } finally {
            graphics.dispose()
        }
        Files.createDirectories(outputDirectory)
        val target = outputDirectory.resolve("$name.png")
        ImageIO.write(image, "png", target.toFile())
        return target
    }

    /** `validate()` needs a peer, which a headless component never has; walk the tree by hand. */
    fun layoutRecursively(component: Component) {
        if (component is Container) {
            component.doLayout()
            component.components.forEach(::layoutRecursively)
        }
    }
}
