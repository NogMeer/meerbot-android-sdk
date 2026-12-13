package ru.meerbot.sdk.ui

import android.graphics.ImageDecoder
import android.graphics.Movie
import android.graphics.drawable.AnimatedImageDrawable
import android.os.Build
import android.widget.ImageView
import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.meerbot.sdk.internal.SdkLog
import java.nio.ByteBuffer

/** ImageDecoder с API 28 декодирует GIF и WebP. На 24–27 Movie воспроизводит GIF. */
@Composable
internal actual fun ChatImage(bytes: ByteArray, bitmap: ImageBitmap, contentDescription: String?, modifier: Modifier) {
    val gif = bytes.size >= 6 && String(bytes, 0, 3, Charsets.US_ASCII) == "GIF"
    val webp = bytes.size >= 16 && String(bytes, 8, 8, Charsets.US_ASCII) == "WEBPVP8X" &&
        bytes.size > 20 && bytes[20].toInt() and 2 != 0
    if ((gif || webp) && !animationsDisabled()) {
        key(bytes) {
            if (Build.VERSION.SDK_INT >= 28) {
                val animated by produceState<AnimatedImageDrawable?>(null, bytes) {
                    value = withContext(Dispatchers.Default) {
                        try {
                            ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, _, _ ->
                                decoder.setTargetSize(bitmap.width, bitmap.height)
                            } as? AnimatedImageDrawable
                        } catch (error: Exception) {
                            SdkLog.warn("animation_decode_failed: ${error.javaClass.simpleName}")
                            null
                        }
                    }
                }
                val drawable = animated
                if (drawable != null) {
                    AndroidView(
                        factory = { context -> ImageView(context).apply {
                            this.contentDescription = contentDescription
                            setImageDrawable(drawable)
                        } },
                        modifier = modifier,
                    )
                    DisposableEffect(drawable) {
                        drawable.start()
                        onDispose { drawable.stop() }
                    }
                    return
                }
            } else if (gif) {
                val movie by produceState<Movie?>(null, bytes) {
                    value = withContext(Dispatchers.Default) { Movie.decodeByteArray(bytes, 0, bytes.size) }
                }
                val animation = movie
                if (animation != null && animation.duration() > 0) {
                    AndroidView(
                        factory = { context -> object : android.view.View(context) {
                            init {
                                this.contentDescription = contentDescription
                                setLayerType(LAYER_TYPE_SOFTWARE, null)
                            }

                            override fun onDraw(canvas: android.graphics.Canvas) {
                                val scale = minOf(width.toFloat() / animation.width(), height.toFloat() / animation.height())
                                animation.setTime((android.os.SystemClock.uptimeMillis() % animation.duration()).toInt())
                                canvas.translate((width - animation.width() * scale) / 2, (height - animation.height() * scale) / 2)
                                canvas.scale(scale, scale)
                                animation.draw(canvas, 0f, 0f)
                                postInvalidateOnAnimation()
                            }
                        } },
                        modifier = modifier,
                    )
                    return
                }
            }
        }
    }
    Image(bitmap, contentDescription, modifier)
}
