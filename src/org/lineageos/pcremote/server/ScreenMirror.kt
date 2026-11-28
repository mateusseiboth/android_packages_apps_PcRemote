package org.lineageos.pcremote.server

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.HardwareBuffer
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display

/**
 * Mirrors a display into an ImageReader and hands each new frame to the server. The virtual
 * display is an auto mirror (CAPTURE_VIDEO_OUTPUT, platform signature): the compositor draws the
 * display's content into it, so nothing is read back unless the screen changed. When the display
 * changes size or rotates, the mirror is rebuilt at the new size and the server follows.
 */
class ScreenMirror(context: Context, private val displayId: Int = Display.DEFAULT_DISPLAY) {
    private val displays = context.getSystemService(DisplayManager::class.java)
    private val thread = HandlerThread("pcremote-mirror").apply { start() }
    private val handler = Handler(thread.looper)
    private var reader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var size = 0 to 0

    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayChanged(id: Int) {
            if (id == displayId && currentSize() != size) rebuild()
        }

        override fun onDisplayAdded(id: Int) = Unit

        override fun onDisplayRemoved(id: Int) = Unit
    }

    /** The display's size now, in pixels, as it is rotated. */
    @Suppress("DEPRECATION")
    fun currentSize(): Pair<Int, Int> {
        val display = displays.getDisplay(displayId) ?: return FALLBACK_SIZE
        val point = Point().also(display::getRealSize)
        return point.x to point.y
    }

    @Suppress("DEPRECATION")
    private fun density(): Int {
        val display = displays.getDisplay(displayId) ?: return DENSITY_FALLBACK
        return DisplayMetrics().also(display::getRealMetrics).densityDpi
    }

    fun start() = handler.post {
        displays.registerDisplayListener(listener, handler)
        rebuild()
    }

    fun stop() = handler.post {
        displays.unregisterDisplayListener(listener)
        release()
    }

    fun quit() {
        stop()
        thread.quitSafely()
    }

    private fun rebuild() {
        release()
        val (width, height) = currentSize()
        size = width to height
        val density = density()
        val imageReader = ImageReader.newInstance(
            width, height, PixelFormat.RGBA_8888, MAX_IMAGES,
            HardwareBuffer.USAGE_CPU_READ_OFTEN or HardwareBuffer.USAGE_GPU_COLOR_OUTPUT,
        )
        imageReader.setOnImageAvailableListener(::onImage, handler)
        val config = VirtualDisplayConfig.Builder(NAME, width, height, density)
            .setSurface(imageReader.surface)
            .setFlags(DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR)
            .setDisplayIdToMirror(displayId)
            .build()
        virtualDisplay = runCatching { displays.createVirtualDisplay(config, handler, null) }
            .onFailure { Log.e(TAG, "cannot mirror display $displayId", it) }
            .getOrNull()
        reader = imageReader
        RemoteNative.refresh()
    }

    private fun onImage(reader: ImageReader) {
        val image = runCatching { reader.acquireLatestImage() }.getOrNull() ?: return
        image.use {
            val plane = it.planes.firstOrNull() ?: return
            RemoteNative.pushFrame(plane.buffer, it.width, it.height, plane.rowStride)
        }
    }

    private fun release() {
        virtualDisplay?.release()
        virtualDisplay = null
        reader?.close()
        reader = null
    }

    private companion object {
        const val TAG = "PcRemote"
        const val NAME = "Remote desktop"
        const val MAX_IMAGES = 3
        const val DENSITY_FALLBACK = 160
        val FALLBACK_SIZE = 1280 to 720
    }
}
