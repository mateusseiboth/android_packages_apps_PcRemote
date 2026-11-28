package org.lineageos.pcremote.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Turns remote access back on after a restart or an update, if the user left it on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action in ACTIONS) RemoteDesktopService.sync(context)
    }

    private companion object {
        val ACTIONS = setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)
    }
}
