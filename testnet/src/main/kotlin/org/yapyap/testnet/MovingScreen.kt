package org.yapyap.testnet

import java.awt.Color
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.image.BufferedImage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * What the container's screen shows while it is shared: squares of random colours, some of them changed 30 times a second.
 * Few of them are a picture that fits any limit; with many it costs an encoder all it is allowed, which then sends smaller
 * frames or fewer of them. The screen is still until [show] and after [stop].
 */
internal object MovingScreen {
    private const val SQUARE = 16
    private const val FRAME_MILLIS = 33L
    private const val FEW = 12
    private const val MANY = 400

    @Volatile
    private var changedPerFrame = FEW

    private val started by lazy {
        val screen = GraphicsEnvironment.getLocalGraphicsEnvironment().defaultScreenDevice.defaultConfiguration.bounds
        val window = Frame().apply {
            isUndecorated = true
            bounds = screen
            isVisible = true
        }
        val picture = BufferedImage(screen.width, screen.height, BufferedImage.TYPE_INT_RGB)
        val clock = Executors.newSingleThreadScheduledExecutor { Thread(it, "moving-screen").apply { isDaemon = true } }
        clock.scheduleAtFixedRate({
            val pen = picture.createGraphics()
            repeat(changedPerFrame) {
                pen.color = Color(Random.nextInt(0xFFFFFF))
                pen.fillRect(Random.nextInt(screen.width), Random.nextInt(screen.height), SQUARE, SQUARE)
            }
            pen.dispose()
            window.graphics?.let {
                it.drawImage(picture, 0, 0, null)
                it.dispose()
            }
        }, 0, FRAME_MILLIS, TimeUnit.MILLISECONDS)
    }

    fun show(wild: Boolean) {
        changedPerFrame = if (wild) MANY else FEW
        started
    }

    fun stop() {
        changedPerFrame = 0
    }
}
