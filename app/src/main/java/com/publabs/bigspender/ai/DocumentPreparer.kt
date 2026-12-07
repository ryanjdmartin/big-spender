package com.publabs.bigspender.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArrayBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** One image or PDF ready to be sent, with a caption telling the model where it came from. */
internal class PreparedPart(val bytes: ByteArray, val mimeType: String, val caption: String)

internal class PreparedDocuments(val parts: List<PreparedPart>, val warnings: List<String> = emptyList())

/** Turns what the user picked into parts that fit the API's limits. Throws [AiException] (TOO_LARGE) when it cannot. */
internal fun interface DocumentPreparer {
    fun prepare(documents: List<DocumentInput>): PreparedDocuments
}

/** Limits from Anthropic's vision and PDF documentation (first-party API, current models). */
internal object ApiLimits {
    /** Longer edges are scaled down on the server anyway, so sending more only costs upload time. */
    const val MAX_IMAGE_EDGE = 2576

    /** Widest slice of a tall image that still fits the per-image budget (1440 x 2576 px = 4784 visual tokens). */
    const val TALL_SLICE_WIDTH = 1440

    /** Per-image dimension rules tighten above 20 images in a request. */
    const val MAX_IMAGES = 20

    /** Images may be 10 MB once base64-encoded; stay far below so several fit comfortably. */
    const val MAX_IMAGE_BYTES = 3_500_000

    /** A request may be 32 MB; base64 adds a third. */
    const val MAX_TOTAL_BYTES = 22_000_000

    val IMAGE_TYPES = setOf("image/jpeg", "image/png", "image/webp", "image/gif")
    const val PDF = "application/pdf"
}

/**
 * How one image is scaled and cut. A phone's scrolling screenshot can be 1080 x 12000 px; scaled to
 * fit the API's longest edge it would be unreadable, so tall images are cut into overlapping slices
 * (the overlap keeps a row that straddles a cut whole in one of them).
 */
internal data class ImagePlan(val scale: Double, val width: Int, val height: Int, val slices: List<IntRange>) {
    val isUnchanged: Boolean get() = scale == 1.0 && slices.size == 1

    companion object {
        const val TALL_RATIO = 2.4
        const val OVERLAP_PX = 200

        fun of(sourceWidth: Int, sourceHeight: Int): ImagePlan {
            require(sourceWidth > 0 && sourceHeight > 0) { "Empty image" }
            val tall = sourceHeight > ApiLimits.MAX_IMAGE_EDGE && sourceHeight.toDouble() / sourceWidth > TALL_RATIO
            val scale = if (tall) {
                minOf(1.0, ApiLimits.TALL_SLICE_WIDTH.toDouble() / sourceWidth)
            } else {
                minOf(1.0, ApiLimits.MAX_IMAGE_EDGE.toDouble() / max(sourceWidth, sourceHeight))
            }
            val width = max(1, (sourceWidth * scale).roundToInt())
            val height = max(1, (sourceHeight * scale).roundToInt())
            if (height <= ApiLimits.MAX_IMAGE_EDGE) return ImagePlan(scale, width, height, listOf(0 until height))
            val step = ApiLimits.MAX_IMAGE_EDGE - OVERLAP_PX
            val count = ceil((height - OVERLAP_PX).toDouble() / step).toInt()
            val slices = (0 until count).map { i ->
                // The last slice is aligned to the bottom so it is full height too.
                val top = if (i == count - 1) height - ApiLimits.MAX_IMAGE_EDGE else i * step
                top until top + ApiLimits.MAX_IMAGE_EDGE
            }
            return ImagePlan(scale, width, height, slices)
        }
    }
}

/**
 * On-device preparation with the platform bitmap APIs: applies the EXIF rotation of camera photos,
 * scales and slices per [ImagePlan], and re-encodes as JPEG when anything changed or the file is
 * heavy. PDFs are passed through (the API reads their pages itself).
 */
internal class AndroidDocumentPreparer : DocumentPreparer {
    override fun prepare(documents: List<DocumentInput>): PreparedDocuments {
        if (documents.isEmpty()) throw AiException(AiErrorKind.INVALID_REQUEST, "Nothing was selected to read.")
        val parts = ArrayList<PreparedPart>()
        val warnings = ArrayList<String>()
        documents.forEachIndexed { index, document ->
            val name = "Document ${index + 1} of ${documents.size}" + (document.fileName?.let { " ($it)" } ?: "")
            when (val type = document.mimeType.lowercase().substringBefore(';').trim()) {
                ApiLimits.PDF -> parts += PreparedPart(document.bytes, ApiLimits.PDF, "$name, PDF")
                in ApiLimits.IMAGE_TYPES, "image/jpg", "image/heic", "image/heif" ->
                    parts += prepareImage(document.bytes, if (type == "image/jpg") "image/jpeg" else type, name)
                else -> throw AiException(AiErrorKind.INVALID_REQUEST, "Files of type $type cannot be read. Use a PNG or JPEG image, or a PDF.")
            }
        }
        if (parts.count { it.mimeType != ApiLimits.PDF } > ApiLimits.MAX_IMAGES) {
            throw AiException(AiErrorKind.TOO_LARGE, "That is too much to read in one go. Import fewer or shorter screenshots at a time.")
        }
        if (parts.sumOf { it.bytes.size.toLong() } > ApiLimits.MAX_TOTAL_BYTES) {
            throw AiException(AiErrorKind.TOO_LARGE, "Those files are too large to send together. Import them separately.")
        }
        return PreparedDocuments(parts, warnings)
    }

    private fun prepareImage(bytes: ByteArray, mimeType: String, name: String): List<PreparedPart> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw AiException(AiErrorKind.INVALID_REQUEST, "That image could not be opened.")
        }
        val rotation = exifRotation(bytes)
        val turned = rotation == 90 || rotation == 270
        val plan = ImagePlan.of(
            if (turned) bounds.outHeight else bounds.outWidth,
            if (turned) bounds.outWidth else bounds.outHeight,
        )
        val sendable = mimeType in ApiLimits.IMAGE_TYPES
        if (plan.isUnchanged && rotation == 0 && sendable && bytes.size <= ApiLimits.MAX_IMAGE_BYTES) {
            return listOf(PreparedPart(bytes, mimeType, name))
        }

        // Decode at a power-of-two reduction when the image is far bigger than needed, to save memory.
        var sample = 1
        while (plan.scale * sample * 2 <= 1.0) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw AiException(AiErrorKind.INVALID_REQUEST, "That image could not be opened.")
        val upright = if (rotation == 0) decoded else {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
                .also { if (it !== decoded) decoded.recycle() }
        }
        val scaled = if (upright.width == plan.width && upright.height == plan.height) upright else {
            Bitmap.createScaledBitmap(upright, plan.width, plan.height, true).also { if (it !== upright) upright.recycle() }
        }
        try {
            return plan.slices.mapIndexed { i, rows ->
                val slice = if (plan.slices.size == 1) scaled else {
                    Bitmap.createBitmap(scaled, 0, rows.first, plan.width, rows.last - rows.first + 1)
                }
                val caption = if (plan.slices.size == 1) name else {
                    "$name, part ${i + 1} of ${plan.slices.size} from top to bottom (consecutive parts overlap by a few rows)"
                }
                PreparedPart(encodeJpeg(slice), "image/jpeg", caption).also { if (slice !== scaled) slice.recycle() }
            }
        } finally {
            scaled.recycle()
        }
    }

    private fun encodeJpeg(bitmap: Bitmap): ByteArray {
        var last = ByteArray(0)
        for (quality in intArrayOf(90, 80, 70, 55)) {
            val out = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
            last = out.toByteArray()
            if (last.size <= ApiLimits.MAX_IMAGE_BYTES) break
        }
        return last
    }

    private fun exifRotation(bytes: ByteArray): Int = runCatching {
        when (ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }.getOrDefault(0)
}

/**
 * Adds [parts] to a user message as `image` / `document` blocks, each after a caption, per the
 * Messages API: `{"type":"image","source":{"type":"base64","media_type":...,"data":...}}`
 * (`"document"` for a PDF). Documents go before the instructions that refer to them.
 */
internal fun JsonArrayBuilder.addDocumentBlocks(parts: List<PreparedPart>) {
    parts.forEach { part ->
        add(
            buildJsonObject {
                put("type", "text")
                put("text", part.caption + ":")
            },
        )
        add(
            buildJsonObject {
                put("type", if (part.mimeType == ApiLimits.PDF) "document" else "image")
                put(
                    "source",
                    buildJsonObject {
                        put("type", "base64")
                        put("media_type", part.mimeType)
                        put("data", Base64.getEncoder().encodeToString(part.bytes))
                    },
                )
            },
        )
    }
}
