package org.lineageos.pcremote.server

import java.nio.ByteBuffer

/**
 * The RDP server library (jni/): FreeRDP's shadow server with an Android subsystem. One server
 * runs at a time. Input and clipboard from clients come back through [ServerCallbacks], on
 * FreeRDP's threads.
 */
object RemoteNative {
    init {
        System.loadLibrary("pcremote_jni")
        check(init()) { "native server did not start" }
    }

    @JvmStatic private external fun init(): Boolean

    /** Listens on `port`; `configDir` keeps the server certificate, `samFile` the user's NT hash. */
    @JvmStatic external fun start(configDir: String, port: Int, samFile: String, width: Int, height: Int, callbacks: ServerCallbacks): Boolean

    @JvmStatic external fun stop()

    /** A frame of the mirrored display, RGBA, in a direct buffer. */
    @JvmStatic external fun pushFrame(buffer: ByteBuffer, width: Int, height: Int, stride: Int)

    /** 44.1 kHz stereo 16 bit PCM. */
    @JvmStatic external fun pushAudio(pcm: ByteArray, length: Int)

    /** The cursor clients draw: ARGB pixels, not premultiplied. */
    @JvmStatic external fun setPointer(argb: IntArray, width: Int, height: Int, hotX: Int, hotY: Int)

    @JvmStatic external fun setClipboardText(text: String?)

    @JvmStatic external fun disconnect(id: Long)

    /** Sends the whole screen again on the next frame. */
    @JvmStatic external fun refresh()

    /** The NT hash of a password in hex, what the SAM file holds instead of the password. */
    @JvmStatic external fun ntHash(password: String): String?
}

/** What clients do, as RDP sends it. Called on FreeRDP's threads. */
interface ServerCallbacks {
    fun onKeyboard(flags: Int, code: Int, unused: Int)
    fun onUnicode(flags: Int, code: Int, unused: Int)
    fun onMouse(flags: Int, x: Int, y: Int)
    fun onExtendedMouse(flags: Int, x: Int, y: Int)
    fun onSynchronize(flags: Int, unused: Int, unused2: Int)

    /** Each entry is "<id>|<address>|<user>". */
    fun onClientsChanged(clients: Array<String>)
    fun onRemoteClipboardText(text: String)
}
