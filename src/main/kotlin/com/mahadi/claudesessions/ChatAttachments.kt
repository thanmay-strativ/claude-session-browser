package com.mahadi.claudesessions

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonPrimitive
import java.awt.Color
import java.awt.RenderingHints
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import javax.imageio.ImageIO
import kotlin.math.max
import kotlin.math.roundToInt

/** An image in the conversation: what kind it is, and a small copy to draw. The full image stays in the transcript file. */
class EntryImage(val mediaType: String, val preview: BufferedImage?)

/** Something the person added to a message besides its text. */
internal sealed class ChatAttachment(val name: String) {

    /** An image, already shrunk and encoded the way it will be sent. [preview] is the small copy shown in the box. */
    class Picture(name: String, val mediaType: String, val bytes: ByteArray, val preview: BufferedImage) : ChatAttachment(name)

    /** Any other file or folder. Claude is handed its path and reads it with its own tools. */
    class FileReference(name: String, val path: String, val isFolder: Boolean = false) : ChatAttachment(name)
}

private const val SEND_SIDE = 1568
private const val PREVIEW_SIDE = 320
private const val PNG_LIMIT_BYTES = 3_500_000
private val PICTURE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "bmp")

/**
 * Turns pasted, dropped and picked things into what goes to Claude Code.
 *
 * Images are scaled down to 1568 pixels on the long side, the size Claude reads at full detail, so
 * a retina screenshot does not travel as a 20 MB message for no gain. A picture that is still large
 * as a PNG is sent as a JPEG instead; the API refuses anything over 5 MB once encoded.
 */
internal object ChatAttachments {

    const val MAX_ATTACHMENTS = 10

    fun fromImage(image: BufferedImage, name: String): ChatAttachment.Picture {
        val sized = scaledToFit(image, SEND_SIDE)
        var mediaType = "image/png"
        var bytes = encode(sized, "png")
        if (bytes.size > PNG_LIMIT_BYTES) {
            mediaType = "image/jpeg"
            bytes = encode(flattened(sized), "jpg")
        }
        return ChatAttachment.Picture(name, mediaType, bytes, scaledToFit(sized, PREVIEW_SIDE))
    }

    /** A picture file becomes an image attachment; anything else, or a picture Java cannot read, a path reference. */
    fun fromFile(file: File): ChatAttachment {
        val reference = ChatAttachment.FileReference(file.name, file.absolutePath, file.isDirectory)
        if (!file.isFile || file.extension.lowercase() !in PICTURE_EXTENSIONS) return reference
        val image = runCatching { ImageIO.read(file) }.getOrNull() ?: return reference
        return fromImage(image, file.name)
    }

    /** The text of the message, followed by one `@path` line for each file reference. */
    fun promptText(text: String, attachments: List<ChatAttachment>): String =
        (listOf(text.trim()) + attachments.filterIsInstance<ChatAttachment.FileReference>().map { "@${it.path}" })
            .filter { it.isNotEmpty() }
            .joinToString("\n")

    /** A plain string when there are no images, otherwise the content blocks Claude Code expects: images first, then the text. */
    fun contentOf(text: String, attachments: List<ChatAttachment>): JsonElement {
        val prompt = promptText(text, attachments)
        val pictures = attachments.filterIsInstance<ChatAttachment.Picture>()
        if (pictures.isEmpty()) return JsonPrimitive(prompt)
        return JsonArray().apply {
            pictures.forEach { add(imageBlock(it)) }
            if (prompt.isNotEmpty()) add(JsonObject().apply {
                addProperty("type", "text")
                addProperty("text", prompt)
            })
        }
    }

    /** A small copy of a base64 image from a transcript, read at reduced size so a large screenshot is cheap to show. */
    fun previewOf(base64: String): BufferedImage? {
        val bytes = runCatching { Base64.getMimeDecoder().decode(base64) }.getOrNull() ?: return null
        return runCatching {
            ImageIO.createImageInputStream(ByteArrayInputStream(bytes)).use { stream ->
                val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull()
                if (reader == null) {
                    null
                } else {
                    try {
                        reader.input = stream
                        val step = (max(reader.getWidth(0), reader.getHeight(0)) / PREVIEW_SIDE).coerceAtLeast(1)
                        val parameters = reader.defaultReadParam.apply { setSourceSubsampling(step, step, 0, 0) }
                        scaledToFit(reader.read(0, parameters), PREVIEW_SIDE)
                    } finally {
                        reader.dispose()
                    }
                }
            }
        }.getOrNull()
    }

    internal fun scaledToFit(image: BufferedImage, side: Int): BufferedImage {
        val longSide = max(image.width, image.height)
        if (longSide <= side) return image
        val ratio = side.toDouble() / longSide
        val width = (image.width * ratio).roundToInt().coerceAtLeast(1)
        val height = (image.height * ratio).roundToInt().coerceAtLeast(1)
        val type = if (image.colorModel.hasAlpha()) BufferedImage.TYPE_INT_ARGB else BufferedImage.TYPE_INT_RGB
        val scaled = BufferedImage(width, height, type)
        val canvas = scaled.createGraphics()
        try {
            canvas.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC)
            canvas.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
            canvas.drawImage(image, 0, 0, width, height, null)
        } finally {
            canvas.dispose()
        }
        return scaled
    }

    private fun flattened(image: BufferedImage): BufferedImage {
        val flat = BufferedImage(image.width, image.height, BufferedImage.TYPE_INT_RGB)
        val canvas = flat.createGraphics()
        try {
            canvas.color = Color.WHITE
            canvas.fillRect(0, 0, image.width, image.height)
            canvas.drawImage(image, 0, 0, null)
        } finally {
            canvas.dispose()
        }
        return flat
    }

    private fun encode(image: BufferedImage, format: String): ByteArray =
        ByteArrayOutputStream().also { ImageIO.write(image, format, it) }.toByteArray()

    private fun imageBlock(picture: ChatAttachment.Picture): JsonObject = JsonObject().apply {
        addProperty("type", "image")
        add("source", JsonObject().apply {
            addProperty("type", "base64")
            addProperty("media_type", picture.mediaType)
            addProperty("data", Base64.getEncoder().encodeToString(picture.bytes))
        })
    }
}
