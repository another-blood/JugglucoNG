package tk.glucodata.ui.setup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.LuminanceSource
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.PhotoScan
import kotlin.math.max

/** Shared by embedded scanners, transmitter setup and the full-screen scanner. */
suspend fun decodeBitmapQr(context: Context, uri: Uri, accepts: (String) -> Boolean = { true }): String? =
    withContext(Dispatchers.IO) { GalleryBarcodeDecoder.decode(context, uri, accepts) }

object GalleryBarcodeDecoder {
    private const val MAX_EDGE = 4096
    private const val MAX_PIXELS = 8_000_000L

    /** Blocking image IO/decoding: callers must use a worker thread. No URI/QR payload is logged. */
    @JvmStatic
    @JvmOverloads
    fun decode(context: Context, uri: Uri, accepts: (String) -> Boolean = { true }): String? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            val width = bounds.outWidth
            val height = bounds.outHeight
            if (width <= 0 || height <= 0) return null

            var sample = 1
            while (max(width, height) / sample > 1600) sample *= 2
            // Try a small image first, then more detail for dense labels, within a memory budget.
            val attempts = linkedSetOf(sample, max(1, sample / 2), 1)
            var firstCandidate: String? = null
            for (sampleSize in attempts) {
                val sampledWidth = (width.toLong() + sampleSize - 1) / sampleSize
                val sampledHeight = (height.toLong() + sampleSize - 1) / sampleSize
                if (max(sampledWidth, sampledHeight) > MAX_EDGE ||
                    sampledWidth * sampledHeight > MAX_PIXELS
                ) continue
                val options = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.RGB_565
                }
                val bitmap = context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, options)
                } ?: continue
                try {
                    val result = decodeCandidates(bitmap, accepts)
                    result.accepted?.let { return it }
                    if (firstCandidate == null) firstCandidate = result.first
                } finally {
                    bitmap.recycle()
                }
            }
            firstCandidate
        } catch (_: Exception) {
            // Cancelled/revoked picker grants, corrupt images and missing codes leave setup intact.
            null
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    internal fun decodeBitmap(bitmap: Bitmap): String? = decodeCandidates(bitmap) { true }.accepted

    private data class Decoded(val accepted: String? = null, val first: String? = null)

    private fun decodeCandidates(bitmap: Bitmap, accepts: (String) -> Boolean): Decoded {
        if (bitmap.width.toLong() * bitmap.height > MAX_PIXELS ||
            max(bitmap.width, bitmap.height) > MAX_EDGE
        ) return Decoded()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val root = quietZone(RGBLuminanceSource(bitmap.width, bitmap.height, pixels))
        var firstCandidate: String? = null
        fun trySource(input: LuminanceSource, formats: List<BarcodeFormat>? = null): String? {
            var source = input
            val hints = mutableMapOf<DecodeHintType, Any>(
                DecodeHintType.TRY_HARDER to true, DecodeHintType.ALSO_INVERTED to true,
            ).apply { if (formats != null) put(DecodeHintType.POSSIBLE_FORMATS, formats) }
            val reader = MultiFormatReader()
            repeat(4) { rotation ->
                try {
                    val text = PhotoScan.trimOuterScannerWhitespace(
                        reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text,
                    )?.takeIf { it.isNotEmpty() }
                    if (text != null) {
                        if (firstCandidate == null) firstCandidate = text
                        if (accepts(text)) return text
                    }
                } catch (_: com.google.zxing.ReaderException) {
                    // Rotation and regional search are recognition attempts only; no payload is altered.
                } finally { reader.reset() }
                if (rotation < 3) source = rotate(source)
            }
            return null
        }
        trySource(root)?.let { return Decoded(it, firstCandidate) }
        if (BinaryBitmap(HybridBinarizer(root)).blackMatrix.enclosingRectangle == null) return Decoded(first = firstCandidate)

        // ZXing's Data Matrix detector starts at the image centre. Packaging photos often
        // place the symbol in a corner. Try bounded, overlapping regions with centres spread
        // across the entire image; crops share pixels and receive their own quiet border.
        // Full-frame QR and 1-D decoding above retain the previous scanner behaviour.
        val shortEdge = minOf(root.width, root.height)
        val columns = (8L * root.width / shortEdge).toInt().coerceIn(1, 16)
        val rows = (8L * root.height / shortEdge).toInt().coerceIn(1, 16)
        val halfEdge = minOf(shortEdge / 2, 512)
        for (row in 0 until rows) for (column in 0 until columns) {
            val x = ((column + 0.5) * root.width / columns).toInt()
            val y = ((row + 0.5) * root.height / rows).toInt()
            val halfWidth = minOf(halfEdge, x, root.width - x)
            val halfHeight = minOf(halfEdge, y, root.height - y)
            if (halfWidth < 16 || halfHeight < 16) continue
            val region = root.crop(x - halfWidth, y - halfHeight, halfWidth * 2, halfHeight * 2)
            trySource(quietZone(region), listOf(BarcodeFormat.DATA_MATRIX, BarcodeFormat.QR_CODE))
                ?.let { return Decoded(it, firstCandidate) }
        }
        return Decoded(first = firstCandidate)
    }

    private fun quietZone(source: LuminanceSource): LuminanceSource {
        val width = source.width + 64
        val height = source.height + 64
        val original = source.matrix
        val padded = ByteArray(width * height) { 0xff.toByte() }
        for (y in 0 until source.height) System.arraycopy(original, y * source.width, padded, (y + 32) * width + 32, source.width)
        return PlanarYUVLuminanceSource(padded, width, height, 0, 0, width, height, false)
    }

    private fun rotate(source: LuminanceSource): LuminanceSource {
        val width = source.width
        val height = source.height
        val original = source.matrix
        val rotated = ByteArray(original.size)
        for (y in 0 until height) for (x in 0 until width) rotated[(width - 1 - x) * height + y] = original[y * width + x]
        return PlanarYUVLuminanceSource(rotated, height, width, 0, 0, height, width, false)
    }
}
