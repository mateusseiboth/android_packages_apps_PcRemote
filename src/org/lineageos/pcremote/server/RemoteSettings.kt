package org.lineageos.pcremote.server

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What the user chose for remote access. The password itself is never stored, only its NT hash. */
data class RemoteConfig(
    val enabled: Boolean = false,
    val port: Int = DEFAULT_PORT,
    val username: String = DEFAULT_USER,
    val ntHash: String? = null,
) {
    val hasPassword: Boolean get() = !ntHash.isNullOrEmpty()

    companion object {
        const val DEFAULT_PORT = 3389
        const val DEFAULT_USER = "pc"
    }
}

/**
 * Remote access settings of the signed-in user, in the app's private storage. Off by default.
 * The service and the settings screen share one instance per process.
 */
class RemoteSettings private constructor(private val context: Context) {
    private val prefs = context.getSharedPreferences("remote", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(read())

    val config: StateFlow<RemoteConfig> = state.asStateFlow()

    /** Where the server keeps its certificate and the SAM file; never backed up. */
    val configDir: File get() = File(context.noBackupFilesDir, "rdp").apply { mkdirs() }
    val samFile: File get() = File(configDir, "SAM")

    fun setEnabled(enabled: Boolean) = write(state.value.copy(enabled = enabled && state.value.hasPassword))

    fun setPort(port: Int) = write(state.value.copy(port = port.coerceIn(1024, 65535)))

    fun setUsername(name: String) = write(state.value.copy(username = name.trim().ifEmpty { RemoteConfig.DEFAULT_USER }))

    fun setPassword(password: String): Boolean {
        val hash = RemoteNative.ntHash(password) ?: return false
        write(state.value.copy(ntHash = hash))
        return true
    }

    /** "user:domain:LM hash:NT hash:::", the format WinPR's NTLM reads; the domain stays empty. */
    fun writeSamFile() {
        val config = state.value
        val hash = config.ntHash ?: return
        samFile.writeText("${config.username}:::${hash.uppercase()}:::\n")
        samFile.setReadable(false, false)
        samFile.setReadable(true, true)
    }

    private fun write(config: RemoteConfig) {
        state.value = config
        prefs.edit()
            .putBoolean(ENABLED, config.enabled)
            .putInt(PORT, config.port)
            .putString(USERNAME, config.username)
            .putString(NT_HASH, config.ntHash)
            .apply()
    }

    private fun read() = RemoteConfig(
        enabled = prefs.getBoolean(ENABLED, false),
        port = prefs.getInt(PORT, RemoteConfig.DEFAULT_PORT),
        username = prefs.getString(USERNAME, null) ?: RemoteConfig.DEFAULT_USER,
        ntHash = prefs.getString(NT_HASH, null),
    )

    companion object {
        private const val ENABLED = "enabled"
        private const val PORT = "port"
        private const val USERNAME = "username"
        private const val NT_HASH = "nt_hash"

        @Volatile private var instance: RemoteSettings? = null

        fun get(context: Context): RemoteSettings =
            instance ?: synchronized(this) { instance ?: RemoteSettings(context.applicationContext).also { instance = it } }
    }
}
