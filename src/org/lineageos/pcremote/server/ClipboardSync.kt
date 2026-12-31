package org.lineageos.pcremote.server

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper

/**
 * Text on the clipboard of the signed-in user goes to the clients, text a client copies comes
 * here. Runs only while a client is connected. The service runs in the background, so reading
 * needs READ_CLIPBOARD_IN_BACKGROUND, and SUPPRESS_CLIPBOARD_ACCESS_NOTIFICATION keeps Android
 * from showing its "pasted from your clipboard" toast on each copy (both platform signature).
 * What came from a client is not sent back.
 */
class ClipboardSync(private val context: Context) {
    private val clipboard = context.getSystemService(ClipboardManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private var lastFromClient: String? = null
    private val listener = ClipboardManager.OnPrimaryClipChangedListener { push() }

    /** The client that just connected gets what is on the clipboard now. */
    fun start() = main.post {
        lastFromClient = null
        clipboard.addPrimaryClipChangedListener(listener)
        push()
    }

    fun stop() = main.post { clipboard.removePrimaryClipChangedListener(listener) }

    fun onClientText(text: String) = main.post {
        lastFromClient = text
        clipboard.setPrimaryClip(ClipData.newPlainText(LABEL, text))
    }

    private fun push() {
        val clip = runCatching { clipboard.primaryClip }.getOrNull() ?: return
        if (clip.itemCount == 0) return
        val text = clip.getItemAt(0).coerceToText(context)?.toString() ?: return
        if (text == lastFromClient) return
        RemoteNative.setClipboardText(text)
    }

    private companion object {
        const val LABEL = "Remote desktop"
    }
}
