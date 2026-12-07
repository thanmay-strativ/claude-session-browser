package com.mahadi.claudesessions.ui

import com.intellij.icons.AllIcons
import com.intellij.openapi.diagnostic.logger
import com.intellij.util.ui.ImageUtil
import com.intellij.util.ui.JBFont
import com.intellij.util.ui.JBUI
import com.mahadi.claudesessions.ChatAttachment
import com.mahadi.claudesessions.ChatAttachments
import java.awt.BasicStroke
import java.awt.Component
import java.awt.Container
import java.awt.Cursor
import java.awt.Dimension
import java.awt.Graphics
import java.awt.Image
import java.awt.LayoutManager
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import java.awt.geom.RoundRectangle2D
import java.io.File
import javax.swing.JComponent
import javax.swing.TransferHandler
import kotlin.math.max

private const val PASTED_IMAGE_NAME = "Pasted image"

private val LOG = logger<AttachmentTransferHandler>()

/**
 * What the clipboard or a drop holds that belongs in the tray: files, or a copied image.
 *
 * A copied image only counts when it has no text beside it, or only its own address or file name,
 * which is what a browser adds. Any other text means the text was meant: copying from a
 * spreadsheet puts a picture of the cells and their contents on the clipboard together.
 */
internal object ClipboardAttachments {

    private val IMAGE_REFERENCE = Regex("""(?i)(https?://|file:/)\S+|[^\n]+\.(png|jpe?g|gif|bmp|tiff?|webp|heic)""")

    fun carriesAttachment(transferable: Transferable): Boolean =
        transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) || carriesImage(transferable)

    /** The attachments to add, or null when this is an ordinary paste of text. */
    fun attachmentsIn(transferable: Transferable): List<ChatAttachment>? {
        val offered = transferable.transferDataFlavors.map { it.mimeType.substringBefore(';') }
        if (transferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
            val files = read(transferable, DataFlavor.javaFileListFlavor, offered) as? List<*>
            val found = files?.filterIsInstance<File>().orEmpty()
            if (found.isNotEmpty()) {
                LOG.info("Reply box took ${found.size} file(s) from the clipboard or a drop (offered: $offered)")
                return found.map(ChatAttachments::fromFile)
            }
        }
        if (carriesImage(transferable)) {
            val image = read(transferable, DataFlavor.imageFlavor, offered) as? Image ?: return null
            LOG.info("Reply box took a copied image of ${image.getWidth(null)}x${image.getHeight(null)} (offered: $offered)")
            return listOf(ChatAttachments.fromImage(ImageUtil.toBufferedImage(image), PASTED_IMAGE_NAME))
        }
        if (transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) {
            LOG.info("Reply box pasted the text and left the copied image, because text came with it (offered: $offered)")
        }
        return null
    }

    private fun carriesImage(transferable: Transferable): Boolean {
        if (!transferable.isDataFlavorSupported(DataFlavor.imageFlavor)) return false
        if (!transferable.isDataFlavorSupported(DataFlavor.stringFlavor)) return true
        val text = (read(transferable, DataFlavor.stringFlavor, emptyList()) as? String)?.trim().orEmpty()
        return text.isEmpty() || IMAGE_REFERENCE.matches(text)
    }

    private fun read(transferable: Transferable, flavor: DataFlavor, offered: List<String>): Any? =
        try {
            transferable.getTransferData(flavor)
        } catch (exception: Exception) {
            LOG.warn("Could not read ${flavor.mimeType.substringBefore(';')} from the clipboard (offered: $offered)", exception)
            null
        }
}

/**
 * Lets the box take what text fields refuse: a copied image, or files dragged in from the Finder.
 *
 * Plain text still goes the way it always did, through [fallback], which is the text area's own
 * handler, so copy, cut, paste and dragging a selection keep working.
 */
internal class AttachmentTransferHandler(
    private val fallback: TransferHandler?,
    private val isAccepting: () -> Boolean,
    private val onAttach: (List<ChatAttachment>) -> Boolean,
) : TransferHandler() {

    override fun canImport(support: TransferSupport): Boolean {
        if (!isAccepting()) return false
        return ClipboardAttachments.carriesAttachment(support.transferable) || fallback?.canImport(support) == true
    }

    override fun importData(support: TransferSupport): Boolean {
        if (!isAccepting()) {
            LOG.info("Reply box refused a paste or drop because it is waiting on another window")
            return false
        }
        val found = ClipboardAttachments.attachmentsIn(support.transferable)
        if (found != null) return onAttach(found)
        return fallback?.importData(support) == true
    }

    override fun getSourceActions(component: JComponent): Int = fallback?.getSourceActions(component) ?: NONE

    override fun exportToClipboard(component: JComponent, clipboard: java.awt.datatransfer.Clipboard, action: Int) {
        fallback?.exportToClipboard(component, clipboard, action)
    }

    override fun exportAsDrag(component: JComponent, event: java.awt.event.InputEvent, action: Int) {
        fallback?.exportAsDrag(component, event, action)
    }
}

/**
 * Lays children out left to right and starts a new line when one no longer fits, reporting the
 * height of all the lines. A plain `FlowLayout` reports one line however many it wraps to, which
 * pushes whatever sits below it out of place.
 */
internal class WrapRowLayout(private val gap: Int) : LayoutManager {

    override fun addLayoutComponent(name: String?, component: Component?) {}

    override fun removeLayoutComponent(component: Component?) {}

    override fun preferredLayoutSize(parent: Container): Dimension = Dimension(0, flow(parent, parent.width, place = false))

    override fun minimumLayoutSize(parent: Container): Dimension = preferredLayoutSize(parent)

    override fun layoutContainer(parent: Container) {
        val needed = flow(parent, parent.width, place = true)
        if (needed != parent.height) parent.revalidate()
    }

    private fun flow(parent: Container, width: Int, place: Boolean): Int {
        val insets = parent.insets
        val available = if (width > 0) width - insets.left - insets.right else Int.MAX_VALUE
        var left = 0
        var top = 0
        var rowHeight = 0
        for (child in parent.components) {
            if (!child.isVisible) continue
            val size = child.preferredSize
            if (left > 0 && left + size.width > available) {
                left = 0
                top += rowHeight + gap
                rowHeight = 0
            }
            if (place) child.setBounds(insets.left + left, insets.top + top, size.width, size.height)
            left += size.width + gap
            rowHeight = max(rowHeight, size.height)
        }
        return insets.top + top + rowHeight + insets.bottom
    }
}

/**
 * One thing waiting to be sent: a small picture for an image or a file icon for anything else, its
 * name, and a cross to take it back out. The cross is the only part that reacts to the pointer.
 */
internal class AttachmentChip(
    private val attachment: ChatAttachment,
    private val onRemove: () -> Unit,
) : JComponent() {

    private var closeHovered = false

    private val padding = JBUI.scale(5)
    private val gap = JBUI.scale(6)
    private val thumbnail = JBUI.scale(22)
    private val close = JBUI.scale(14)
    private val label: String
    private val size: Dimension

    init {
        font = JBFont.small()
        isOpaque = false
        val metrics = getFontMetrics(font)
        label = ellipsized(attachment.name, metrics, JBUI.scale(120))
        size = Dimension(padding + thumbnail + gap + metrics.stringWidth(label) + gap + close + padding, thumbnail + JBUI.scale(6))
        toolTipText = (attachment as? ChatAttachment.FileReference)?.path ?: attachment.name
        addMouseListener(object : MouseAdapter() {
            override fun mouseExited(event: MouseEvent) = hoverClose(false)

            override fun mouseReleased(event: MouseEvent) {
                if (closeBounds().contains(event.point)) onRemove()
            }
        })
        addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(event: MouseEvent) = hoverClose(closeBounds().contains(event.point))
        })
    }

    private fun closeBounds() = Rectangle(width - padding - close, (height - close) / 2, close, close)

    private fun hoverClose(hovered: Boolean) {
        if (closeHovered == hovered) return
        closeHovered = hovered
        cursor = Cursor.getPredefinedCursor(if (hovered) Cursor.HAND_CURSOR else Cursor.DEFAULT_CURSOR)
        repaint()
    }

    private fun ellipsized(text: String, metrics: java.awt.FontMetrics, maxWidth: Int): String {
        if (metrics.stringWidth(text) <= maxWidth) return text
        var shortened = text
        while (shortened.length > 1 && metrics.stringWidth("$shortened…") > maxWidth) shortened = shortened.dropLast(1)
        return "$shortened…"
    }

    override fun getPreferredSize(): Dimension = size

    override fun getMinimumSize(): Dimension = size

    override fun getMaximumSize(): Dimension = size

    override fun paintComponent(graphics: Graphics) {
        val canvas = Ui.antialiased(graphics.create())
        try {
            val radius = JBUI.scale(8)
            canvas.color = Ui.CHIP_SURFACE
            canvas.fillRoundRect(0, 0, width - 1, height - 1, radius, radius)
            canvas.color = Ui.CARD_BORDER
            canvas.drawRoundRect(0, 0, width - 1, height - 1, radius, radius)

            paintThumbnail(canvas, padding, (height - thumbnail) / 2)

            canvas.font = font
            val metrics = canvas.fontMetrics
            canvas.color = Ui.ink
            canvas.drawString(label, padding + thumbnail + gap, (height - metrics.height) / 2 + metrics.ascent)

            paintClose(canvas)
        } finally {
            canvas.dispose()
        }
    }

    private fun paintThumbnail(canvas: java.awt.Graphics2D, left: Int, top: Int) {
        val picture = attachment as? ChatAttachment.Picture
        if (picture == null) {
            val icon = if ((attachment as? ChatAttachment.FileReference)?.isFolder == true) AllIcons.Nodes.Folder else AllIcons.FileTypes.Any_type
            icon.paintIcon(this, canvas, left + (thumbnail - icon.iconWidth) / 2, top + (thumbnail - icon.iconHeight) / 2)
            return
        }
        val clip = canvas.clip
        canvas.clip = RoundRectangle2D.Float(left.toFloat(), top.toFloat(), thumbnail.toFloat(), thumbnail.toFloat(), JBUI.scale(5).toFloat(), JBUI.scale(5).toFloat())
        val preview = picture.preview
        val ratio = max(thumbnail.toDouble() / preview.width, thumbnail.toDouble() / preview.height)
        val drawnWidth = (preview.width * ratio).toInt()
        val drawnHeight = (preview.height * ratio).toInt()
        canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
        canvas.drawImage(preview, left + (thumbnail - drawnWidth) / 2, top + (thumbnail - drawnHeight) / 2, drawnWidth, drawnHeight, null)
        canvas.clip = clip
    }

    private fun paintClose(canvas: java.awt.Graphics2D) {
        val bounds = closeBounds()
        if (closeHovered) {
            canvas.color = Ui.TRACK
            canvas.fillOval(bounds.x, bounds.y, bounds.width, bounds.height)
        }
        canvas.color = if (closeHovered) Ui.ink else Ui.inkMuted
        canvas.stroke = BasicStroke(JBUI.scale(1).toFloat() * 1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND)
        val reach = JBUI.scale(3)
        val centerX = bounds.centerX.toInt()
        val centerY = bounds.centerY.toInt()
        canvas.drawLine(centerX - reach, centerY - reach, centerX + reach, centerY + reach)
        canvas.drawLine(centerX - reach, centerY + reach, centerX + reach, centerY - reach)
    }
}
