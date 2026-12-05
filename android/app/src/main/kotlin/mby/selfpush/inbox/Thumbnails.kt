package mby.selfpush.inbox

import android.content.ContentResolver
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.LruCache
import android.util.Size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Small previews of downloaded pictures, decoded at about the size they show
 * and kept for the inbox's next scroll past them.
 */
internal object Thumbnails {
    /** Longest side of a preview, in pixels: sharp at full width on a phone, small in memory. */
    const val MAX_SIDE = 1080

    private val cache = object : LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    fun cached(uri: Uri): ImageBitmap? = cache.get(uri.toString())

    /** Decodes [uri] off the main thread; null when it isn't a picture Android can read. */
    suspend fun load(resolver: ContentResolver, uri: Uri): ImageBitmap? = cached(uri) ?: withContext(Dispatchers.IO) {
        try {
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                decoder.setTargetSampleSize(sampleSize(info.size))
                // Software bitmaps draw anywhere and are cheap to keep at this size.
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
            bitmap.asImageBitmap().also { cache.put(uri.toString(), it) }
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            // A file the decoder refuses, or one deleted meanwhile.
            null
        }
    }

    /** The power of two that brings the longest side down to about [MAX_SIDE]. */
    private fun sampleSize(size: Size): Int {
        var sample = 1
        while (maxOf(size.width, size.height) / (sample * 2) >= MAX_SIDE) sample *= 2
        return sample
    }
}

/** The preview of the picture at [uri], or null while it loads or if it can't be read. */
@Composable
internal fun rememberThumbnail(resolver: ContentResolver, uri: Uri): State<ImageBitmap?> =
    produceState(Thumbnails.cached(uri), resolver, uri) {
        if (value == null) value = Thumbnails.load(resolver, uri)
    }
