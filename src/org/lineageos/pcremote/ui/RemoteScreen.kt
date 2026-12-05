package org.lineageos.pcremote.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Router
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.lineageos.pcremote.R
import org.lineageos.pcremote.server.NetworkAddresses
import org.lineageos.pcremote.server.RemoteClient
import org.lineageos.pcremote.server.RemoteConfig
import org.lineageos.pcremote.server.RemoteDesktopService
import org.lineageos.pcremote.server.RemoteNative
import org.lineageos.pcremote.server.RemoteSettings
import org.lineageos.pcremote.server.RemoteState
import org.lineageos.pcremote.server.ServerStatus

private val CARD = RoundedCornerShape(16.dp)
private const val MIN_PASSWORD = 6
private const val ADDRESS_REFRESH_MS = 5000L

/** Which dialog is open. */
private enum class Editing { NONE, PASSWORD, USER, PORT }

/** The status line under the switch: what the server is doing. */
private fun statusText(enabled: Boolean, status: ServerStatus, clients: Int): Int = when {
    !enabled -> R.string.status_off
    status == ServerStatus.FAILED -> R.string.status_failed
    clients > 0 -> R.string.status_connected
    status == ServerStatus.LISTENING -> R.string.status_listening
    else -> R.string.status_starting
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val settings = remember { RemoteSettings.get(context) }
    val config by settings.config.collectAsState()
    val status by RemoteState.status.collectAsState()
    val clients by RemoteState.clients.collectAsState()
    var editing by remember { mutableStateOf(Editing.NONE) }
    var enableAfterPassword by remember { mutableStateOf(false) }

    val setEnabled = { on: Boolean ->
        if (on && !config.hasPassword) {
            enableAfterPassword = true
            editing = Editing.PASSWORD
        } else {
            settings.setEnabled(on)
            RemoteDesktopService.sync(context)
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.app_name)) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back)) } },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
            )
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 720.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                MainSwitch(config.enabled, statusText(config.enabled, status, clients.size), setEnabled)
                if (config.enabled) HowToConnect(config)
                if (config.enabled) ConnectedNow(clients)
                AccessCard(config) { editing = it }
            }
        }
    }

    EditDialogs(editing, config, settings, onDone = { changed ->
        editing = Editing.NONE
        if (changed && enableAfterPassword && settings.config.value.hasPassword) {
            settings.setEnabled(true)
            RemoteDesktopService.sync(context)
        } else if (changed) {
            RemoteDesktopService.restart(context)
        }
        enableAfterPassword = false
    })
}

@Composable
private fun Card(content: @Composable () -> Unit) {
    Surface(shape = CARD, color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun CardTitle(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
}

@Composable
private fun MainSwitch(enabled: Boolean, status: Int, onChange: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = CARD, color = if (enabled) colors.primaryContainer else colors.surface, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.clickable { onChange(!enabled) }.padding(20.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(48.dp).clip(CircleShape).background(colors.secondaryContainer), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.DesktopWindows, contentDescription = null, tint = colors.onSecondaryContainer)
            }
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.switch_title), style = MaterialTheme.typography.titleLarge)
                Text(stringResource(status), style = MaterialTheme.typography.bodyMedium)
            }
            Switch(checked = enabled, onCheckedChange = onChange)
        }
    }
}

@Composable
private fun HowToConnect(config: RemoteConfig) {
    val context = LocalContext.current
    var addresses by remember { mutableStateOf(NetworkAddresses.current(context)) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(ADDRESS_REFRESH_MS)
            addresses = NetworkAddresses.current(context)
        }
    }
    Card {
        CardTitle(R.string.connect_title)
        Text(stringResource(R.string.connect_text), style = MaterialTheme.typography.bodyMedium)
        if (addresses.isEmpty()) Text(stringResource(R.string.connect_no_network), color = MaterialTheme.colorScheme.error)
        addresses.forEach { address -> CopyRow(Icons.Filled.Router, R.string.label_address, RemoteDesktopService.addressText(address, config.port)) }
        CopyRow(Icons.Filled.Person, R.string.label_user, config.username)
        InfoRow(Icons.Filled.Password, R.string.label_password, stringResource(R.string.password_yours))
    }
}

@Composable
private fun InfoRow(icon: ImageVector, label: Int, value: String, trailing: @Composable () -> Unit = {}) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 16.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace))
        }
        trailing()
    }
}

@Composable
private fun CopyRow(icon: ImageVector, label: Int, value: String) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    InfoRow(icon, label, value) {
        IconButton(onClick = { clipboard.setText(AnnotatedString(value)) }) {
            Icon(Icons.Filled.ContentCopy, contentDescription = stringResource(R.string.action_copy))
        }
    }
}

@Composable
private fun ConnectedNow(clients: List<RemoteClient>) {
    Card {
        CardTitle(R.string.clients_title)
        if (clients.isEmpty()) Text(stringResource(R.string.clients_none), style = MaterialTheme.typography.bodyMedium)
        clients.forEach { client ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(client.address.ifBlank { stringResource(R.string.client_unknown) }, style = MaterialTheme.typography.bodyLarge)
                    if (client.user.isNotBlank()) {
                        Text(stringResource(R.string.client_user, client.user), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                OutlinedButton(onClick = { RemoteNative.disconnect(client.id) }) {
                    Icon(Icons.Filled.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.action_disconnect))
                }
            }
        }
    }
}

@Composable
private fun AccessCard(config: RemoteConfig, onEdit: (Editing) -> Unit) {
    Card {
        CardTitle(R.string.access_title)
        AccessRow(Icons.Filled.Person, R.string.label_user, config.username) { onEdit(Editing.USER) }
        val password = stringResource(if (config.hasPassword) R.string.password_set else R.string.password_not_set)
        AccessRow(Icons.Filled.Password, R.string.label_password, password) { onEdit(Editing.PASSWORD) }
        AccessRow(Icons.Filled.Router, R.string.label_port, config.port.toString()) { onEdit(Editing.PORT) }
    }
}

/** An editable setting: the same tonal row as the connection details, with a pencil at the end. */
@Composable
private fun AccessRow(icon: ImageVector, label: Int, value: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh).padding(start = 16.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f).padding(vertical = 10.dp)) {
            Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyLarge)
        }
        Icon(Icons.Filled.Edit, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun EditDialogs(editing: Editing, config: RemoteConfig, settings: RemoteSettings, onDone: (Boolean) -> Unit) {
    when (editing) {
        Editing.NONE -> Unit
        Editing.PASSWORD -> PasswordDialog(onDone = { password ->
            onDone(password != null && settings.setPassword(password))
        })
        Editing.USER -> TextDialog(R.string.label_user, config.username, KeyboardType.Ascii, valid = { USER_NAME.matches(it) }) { value ->
            value?.let(settings::setUsername)
            onDone(value != null)
        }
        Editing.PORT -> TextDialog(R.string.label_port, config.port.toString(), KeyboardType.Number, valid = { it.toIntOrNull() in 1024..65535 }) { value ->
            value?.toIntOrNull()?.let(settings::setPort)
            onDone(value != null)
        }
    }
}

/** Letters, digits, dot, dash and underscore: what any RDP client accepts as a user name. */
private val USER_NAME = Regex("[A-Za-z0-9._-]{1,32}")

@Composable
private fun TextDialog(title: Int, initial: String, keyboard: KeyboardType, valid: (String) -> Boolean, onResult: (String?) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = { onResult(null) },
        title = { Text(stringResource(title)) },
        text = {
            OutlinedTextField(value, { value = it.trim() }, singleLine = true, isError = !valid(value), keyboardOptions = KeyboardOptions(keyboardType = keyboard))
        },
        confirmButton = { TextButton(onClick = { onResult(value) }, enabled = valid(value)) { Text(stringResource(R.string.action_save)) } },
        dismissButton = { TextButton(onClick = { onResult(null) }) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun PasswordDialog(onDone: (String?) -> Unit) {
    var password by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    val longEnough = password.length >= MIN_PASSWORD
    val same = password == confirm
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text(stringResource(R.string.password_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.password_text, MIN_PASSWORD), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    password, { password = it }, singleLine = true, label = { Text(stringResource(R.string.label_password)) },
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                OutlinedTextField(
                    confirm, { confirm = it }, singleLine = true, label = { Text(stringResource(R.string.label_password_again)) },
                    isError = confirm.isNotEmpty() && !same,
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = { TextButton(onClick = { onDone(password) }, enabled = longEnough && same) { Text(stringResource(R.string.action_save)) } },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text(stringResource(R.string.action_cancel)) } },
    )
}
