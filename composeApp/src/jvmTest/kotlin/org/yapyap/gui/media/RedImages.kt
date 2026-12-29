package org.yapyap.gui.media

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.asImage
import coil3.request.SuccessResult
import org.jetbrains.skia.Bitmap
import kotlin.coroutines.EmptyCoroutineContext

const val RED = 0xFFFF0000.toInt()

/** Loads every picture at once, as one of 80 by 40 pixels that is all [RED]. */
fun redImages(): ImageLoader = ImageLoader.Builder(PlatformContext.INSTANCE)
    .coroutineContext(EmptyCoroutineContext)
    .components {
        add { chain ->
            val wide = Bitmap().apply {
                allocN32Pixels(80, 40)
                erase(RED)
            }
            SuccessResult(wide.asImage(), chain.request)
        }
    }
    .build()
