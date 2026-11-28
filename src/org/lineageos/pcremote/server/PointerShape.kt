package org.lineageos.pcremote.server

import android.content.Context
import android.graphics.Bitmap
import android.view.PointerIcon

/**
 * The system arrow, sent to clients as their cursor. Android does not tell apps which cursor
 * another app shows, so clients keep the arrow.
 */
object PointerShape {
    fun send(context: Context) {
        val icon = runCatching { PointerIcon.getLoadedSystemIcon(context, PointerIcon.TYPE_ARROW, false, 1f) }.getOrNull()
        val bitmap = icon?.bitmap ?: return
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.copy(Bitmap.Config.ARGB_8888, false).getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        RemoteNative.setPointer(pixels, bitmap.width, bitmap.height, hotspot(icon, "mHotSpotX"), hotspot(icon, "mHotSpotY"))
    }

    /** The hot spot has no getter; the arrow's tip is the top left corner when it cannot be read. */
    private fun hotspot(icon: PointerIcon, field: String): Int = runCatching {
        PointerIcon::class.java.getDeclaredField(field).apply { isAccessible = true }.getFloat(icon).toInt()
    }.getOrDefault(0)
}
