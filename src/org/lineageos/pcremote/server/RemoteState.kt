package org.lineageos.pcremote.server

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Someone connected: the server's id for them, where from and as whom. */
data class RemoteClient(val id: Long, val address: String, val user: String) {
    companion object {
        fun parse(line: String): RemoteClient? {
            val parts = line.split('|', limit = 3)
            val id = parts.getOrNull(0)?.toLongOrNull() ?: return null
            return RemoteClient(id, parts.getOrElse(1) { "" }, parts.getOrElse(2) { "" })
        }
    }
}

enum class ServerStatus { STOPPED, LISTENING, FAILED }

/** What the settings screen shows about the running server. */
object RemoteState {
    private val statusFlow = MutableStateFlow(ServerStatus.STOPPED)
    private val clientsFlow = MutableStateFlow<List<RemoteClient>>(emptyList())

    val status: StateFlow<ServerStatus> = statusFlow.asStateFlow()
    val clients: StateFlow<List<RemoteClient>> = clientsFlow.asStateFlow()

    fun setStatus(status: ServerStatus) {
        statusFlow.value = status
        if (status != ServerStatus.LISTENING) clientsFlow.value = emptyList()
    }

    fun setClients(clients: List<RemoteClient>) {
        clientsFlow.value = clients
    }
}
