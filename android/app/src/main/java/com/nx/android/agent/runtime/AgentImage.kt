package com.nx.android.agent.runtime

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.nx.android.agent.AgentImageAttachment
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * The player's pictures, read and squeezed before they go to the engine.
 *
 * One job only: take a picked image and turn it into an [AgentImageAttachment] the pi RPC
 * `prompt` command can carry (`images: [{type, data, mimeType}]`). The engine's session file
 * keeps its own copy once the turn is sent; the app holds the base64 in memory and in the
 * rendered message only — no extra file of its own.
 *
 * A phone screenshot is 2560x1600 or more: its base64 is 5–10 MB and eats the free tier's daily
 * tokens in one turn. So every image is downsampled to a 1568 px long edge and re-encoded as
 * JPEG quality 80 first; anything still over 2 MB is refused instead of sent.
 */
object AgentImage {

    private const val TAG = "nx2a-agent-image"

    /** The long edge after downsampling: enough for the model to read a game screen. */
    const val MAX_DIMENSION_PX = 1568

    /** A compressed image over this is refused, not sent. */
    const val MAX_BYTES = 2 * 1024 * 1024

    /** The JPEG quality the downsampled image is encoded at. */
    const val JPEG_QUALITY = 80

    /** The thumbnail's long edge for the preview strip and the history bubbles. */
    const val THUMBNAIL_PX = 256

    /** The image formats the engine's ImageContent accepts. */
    private val ACCEPTED_TYPES = setOf("image/png", "image/jpeg", "image/webp")

    /**
     * Read one picked image, downsample and base64 it.
     *
     * Fails when the image cannot be read, is not a supported format, or is still over
     * [MAX_BYTES] after compression — the caller shows the failure's message to the player.
     */
    suspend fun load(context: Context, uri: Uri): Result<AgentImageAttachment> =
        withContext(Dispatchers.IO) {
            runCatching {
                val resolver = context.contentResolver
                val mimeType = resolver.getType(uri)?.lowercase().orEmpty()
                if (mimeType.isNotBlank() && mimeType !in ACCEPTED_TYPES) {
                    throw IllegalArgumentException("unsupported image type: $mimeType")
                }
                val bytes = resolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalArgumentException("cannot read the image")
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                    throw IllegalArgumentException("cannot read the image")
                }
                val sample = sampleSize(bounds.outWidth, bounds.outHeight, MAX_DIMENSION_PX)
                val decoded = BitmapFactory.decodeByteArray(
                    bytes, 0, bytes.size,
                    BitmapFactory.Options().apply { inSampleSize = sample },
                ) ?: throw IllegalArgumentException("cannot read the image")
                val scaled = scaleTo(decoded, MAX_DIMENSION_PX)
                if (scaled !== decoded) decoded.recycle()
                val out = ByteArrayOutputStream()
                try {
                    if (!scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) {
                        throw IllegalStateException("cannot compress the image")
                    }
                    val compressed = out.toByteArray()
                    if (compressed.size > MAX_BYTES) {
                        throw IllegalArgumentException(
                            "image is still over ${MAX_BYTES / 1024 / 1024} MB after compression",
                        )
                    }
                    AgentImageAttachment(
                        id = UUID.randomUUID().toString(),
                        fileName = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
                            ?: "image.jpg",
                        mimeType = "image/jpeg",
                        base64 = Base64.encodeToString(compressed, Base64.NO_WRAP),
                        width = scaled.width,
                        height = scaled.height,
                    )
                } finally {
                    scaled.recycle()
                }
            }.onFailure { Log.d(TAG, "load failed: ${it.message}") }
        }

    /** Decode a base64 attachment into a thumbnail bitmap for the preview strip and bubbles. */
    fun decodeThumbnail(base64: String, maxSize: Int = THUMBNAIL_PX): Bitmap? {
        val bytes = runCatching { Base64.decode(base64, Base64.DEFAULT) }.getOrNull() ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val sample = sampleSize(bounds.outWidth, bounds.outHeight, maxSize)
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }

    /** The downsample factor that brings the long edge under [maxEdge]. */
    internal fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        val longEdge = maxOf(width, height)
        if (longEdge <= maxEdge) return 1
        var sample = 1
        while (longEdge / sample > maxEdge) sample *= 2
        return sample
    }

    /** Scale the bitmap so its long edge is at most [maxEdge] (returns the input when already small). */
    private fun scaleTo(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longEdge = maxOf(bitmap.width, bitmap.height)
        if (longEdge <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true,
        )
    }
}
