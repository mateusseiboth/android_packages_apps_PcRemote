package org.lineageos.pcremote.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.outlined.Computer
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DesktopAccessDisabled
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Router
import androidx.compose.material.icons.outlined.SettingsEthernet
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalIconButton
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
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

private const val MIN_PASSWORD = 6
private const val ADDRESS_REFRESH_MS = 5000L

/** From this width the connection details and the settings sit side by side. */
private val TWO_COLUMN_WIDTH = 900.dp

/** Which dialog is open. */
private enum class Editing { NONE, PASSWORD, USER, PORT }

/** What the server is doing, as the person reads it. */
private enum class Phase(val text: Int) {
    OFF(R.string.status_off),
    STARTING(R.string.status_starting),
    LISTENING(R.string.status_listening),
    CONNECTED(R.string.status_connected),
    FAILED(R.string.status_failed),
}

/** The phase shown under the switch: the first rule that applies. */
private fun phaseOf(enabled: Boolean, status: ServerStatus, clients: Int): Phase = when {
    !enabled -> Phase.OFF
    status == ServerStatus.FAILED -> Phase.FAILED
    clients > 0 -> Phase.CONNECTED
    status == ServerStatus.LISTENING -> Phase.LISTENING
    else -> Phase.STARTING
}

/** The colors of the header card for each phase. */
private data class Tone(val container: Color, val content: Color, val badge: Color, val onBadge: Color)

@Composable
private fun toneOf(phase: Phase): Tone {
    val c = MaterialTheme.colorScheme
    return mapOf(
        Phase.OFF to Tone(c.surface, c.onSurface, c.secondaryContainer, c.onSecondaryContainer),
        Phase.STARTING to Tone(c.secondaryContainer, c.onSecondaryContainer, c.secondary, c.onSecondary),
        Phase.LISTENING to Tone(c.primaryContainer, c.onPrimaryContainer, c.primary, c.onPrimary),
        Phase.CONNECTED to Tone(c.tertiaryContainer, c.onTertiaryContainer, c.tertiary, c.onTertiary),
        Phase.FAILED to Tone(c.errorContainer, c.onErrorContainer, c.error, c.onError),
    ).getValue(phase)
}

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

    Scaffold(containerColor = MaterialTheme.colorScheme.surfaceContainer) { padding ->
        BoxWithConstraints(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.TopCenter) {
            val isWide = maxWidth >= TWO_COLUMN_WIDTH
            Column(
                Modifier.widthIn(max = PAGE_MAX_WIDTH).fillMaxWidth().verticalScroll(rememberScrollState())
                    .padding(start = PAGE_PADDING, end = PAGE_PADDING, bottom = PAGE_PADDING, top = 8.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp),
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.action_back))
                }
                HeaderCard(config.enabled, phaseOf(config.enabled, status, clients.size), setEnabled)
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        AnimatedVisibility(config.enabled) { HowToConnect(config) }
                        if (!isWide) AnimatedVisibility(config.enabled) { ConnectedNow(clients) }
                        if (!isWide) AccessSection(config) { editing = it }
                    }
                    if (isWide) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                            AnimatedVisibility(config.enabled) { ConnectedNow(clients) }
                            AccessSection(config) { editing = it }
                        }
                    }
                }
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

/** The page's header and main switch: icon, title, what the server is doing, and the switch. Its tone follows the phase. */
@Composable
private fun HeaderCard(enabled: Boolean, phase: Phase, onChange: (Boolean) -> Unit) {
    val tone = toneOf(phase)
    val container by animateColorAsState(tone.container, label = "headerContainer")
    val content by animateColorAsState(tone.content, label = "headerContent")
    val badge by animateColorAsState(tone.badge, label = "headerBadge")
    Surface(
        onClick = { onChange(!enabled) },
        modifier = Modifier.fillMaxWidth(),
        shape = PanelShape,
        color = container,
        contentColor = content,
    ) {
        Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
            Box {
                IconBadge(Icons.Filled.DesktopWindows, size = 72.dp, shape = RoundedCornerShape(22.dp), container = badge, content = tone.onBadge)
                if (phase == Phase.LISTENING || phase == Phase.CONNECTED) LiveDot(Modifier.align(Alignment.TopEnd), badge)
            }
            Spacer(Modifier.width(20.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.switch_title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                AnimatedContent(phase, label = "phase") { shown ->
                    Text(stringResource(shown.text), style = MaterialTheme.typography.bodyLarge, color = content.copy(alpha = 0.85f))
                }
            }
            Spacer(Modifier.width(16.dp))
            Switch(checked = enabled, onCheckedChange = onChange)
        }
    }
}

/** A dot that breathes while the server is on: it is live. */
@Composable
private fun LiveDot(modifier: Modifier, color: Color) {
    val scale by rememberInfiniteTransition(label = "live").animateFloat(
        initialValue = 0.7f,
        targetValue = 1.15f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "liveScale",
    )
    Box(
        modifier.size(18.dp).graphicsLayer { scaleX = scale; scaleY = scale }.clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface).padding(3.dp).clip(CircleShape).background(color),
    )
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
    SettingsSection(stringResource(R.string.connect_title), Modifier.animateContentSize()) {
        Text(
            stringResource(R.string.connect_text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
        )
        if (addresses.isEmpty()) NoNetworkBanner()
        addresses.forEach { address ->
            DetailRow(Icons.Outlined.Router, R.string.label_address, RemoteDesktopService.addressText(address, config.port), isCopyable = true)
        }
        RowDivider()
        DetailRow(Icons.Outlined.Person, R.string.label_user, config.username, isCopyable = true)
        RowDivider()
        DetailRow(Icons.Outlined.Password, R.string.label_password, stringResource(R.string.password_yours), isCopyable = false)
    }
}

/** No network: a tonal error card with an icon. */
@Composable
private fun NoNetworkBanner() {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clip(RowShape)
            .background(MaterialTheme.colorScheme.errorContainer).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.WifiOff, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
        Spacer(Modifier.width(12.dp))
        Text(stringResource(R.string.connect_no_network), color = MaterialTheme.colorScheme.onErrorContainer, style = MaterialTheme.typography.bodyMedium)
    }
}

/** A connection detail: tonal icon, label, the value in monospace, and a copy button when it can be typed. */
@Composable
private fun DetailRow(icon: ImageVector, label: Int, value: String, isCopyable: Boolean) {
    @Suppress("DEPRECATION")
    val clipboard = LocalClipboardManager.current
    SettingRow(
        icon,
        stringResource(label),
        null,
        onClick = { clipboard.setText(AnnotatedString(value)) }.takeIf { isCopyable },
        supporting = {
            Text(
                value,
                style = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace.takeIf { isCopyable } ?: FontFamily.Default),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        },
    ) {
        if (isCopyable) {
            FilledTonalIconButton(onClick = { clipboard.setText(AnnotatedString(value)) }) {
                Icon(Icons.Outlined.ContentCopy, contentDescription = stringResource(R.string.action_copy), modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun ConnectedNow(clients: List<RemoteClient>) {
    SettingsSection(stringResource(R.string.clients_title), Modifier.animateContentSize()) {
        if (clients.isEmpty()) {
            EmptyState(
                Icons.Outlined.DesktopAccessDisabled,
                stringResource(R.string.clients_none),
                Modifier.padding(vertical = 0.dp),
            )
        }
        clients.forEachIndexed { index, client ->
            if (index > 0) RowDivider()
            ClientRow(client)
        }
    }
}

/** Someone connected: the address in monospace, the user, and Disconnect. */
@Composable
private fun ClientRow(client: RemoteClient) {
    SettingRow(
        Icons.Outlined.Computer,
        client.address.ifBlank { stringResource(R.string.client_unknown) },
        client.user.takeIf { it.isNotBlank() }?.let { stringResource(R.string.client_user, it) },
        onClick = null,
    ) {
        OutlinedButton(
            onClick = { RemoteNative.disconnect(client.id) },
            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
        ) {
            Icon(Icons.Outlined.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(stringResource(R.string.action_disconnect))
        }
    }
}

@Composable
private fun AccessSection(config: RemoteConfig, onEdit: (Editing) -> Unit) {
    SettingsSection(stringResource(R.string.access_title)) {
        AccessRow(Icons.Outlined.Person, R.string.label_user, config.username) { onEdit(Editing.USER) }
        RowDivider()
        val password = stringResource(if (config.hasPassword) R.string.password_set else R.string.password_not_set)
        AccessRow(Icons.Outlined.Password, R.string.label_password, password) { onEdit(Editing.PASSWORD) }
        RowDivider()
        AccessRow(Icons.Outlined.SettingsEthernet, R.string.label_port, config.port.toString()) { onEdit(Editing.PORT) }
    }
}

/** An editable setting: tonal icon, label and value, and a pencil; the whole row opens the editor. */
@Composable
private fun AccessRow(icon: ImageVector, label: Int, value: String, onClick: () -> Unit) {
    SettingRow(icon, stringResource(label), value, onClick = onClick) {
        Icon(Icons.Outlined.Edit, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun EditDialogs(editing: Editing, config: RemoteConfig, settings: RemoteSettings, onDone: (Boolean) -> Unit) {
    when (editing) {
        Editing.NONE -> Unit
        Editing.PASSWORD -> PasswordDialog(onDone = { password ->
            onDone(password != null && settings.setPassword(password))
        })
        Editing.USER -> TextDialog(Icons.Outlined.Person, R.string.label_user, config.username, KeyboardType.Ascii, valid = { USER_NAME.matches(it) }) { value ->
            value?.let(settings::setUsername)
            onDone(value != null)
        }
        Editing.PORT -> TextDialog(Icons.Outlined.SettingsEthernet, R.string.label_port, config.port.toString(), KeyboardType.Number, valid = { it.toIntOrNull() in 1024..65535 }) { value ->
            value?.toIntOrNull()?.let(settings::setPort)
            onDone(value != null)
        }
    }
}

/** Letters, digits, dot, dash and underscore: what any RDP client accepts as a user name. */
private val USER_NAME = Regex("[A-Za-z0-9._-]{1,32}")

@Composable
private fun DialogIcon(icon: ImageVector) {
    IconBadge(
        icon,
        size = 56.dp,
        shape = RoundedCornerShape(18.dp),
        container = MaterialTheme.colorScheme.primaryContainer,
        content = MaterialTheme.colorScheme.onPrimaryContainer,
    )
}

@Composable
private fun TextDialog(icon: ImageVector, title: Int, initial: String, keyboard: KeyboardType, valid: (String) -> Boolean, onResult: (String?) -> Unit) {
    var value by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = { onResult(null) },
        icon = { DialogIcon(icon) },
        title = { Text(stringResource(title), fontWeight = FontWeight.SemiBold) },
        text = {
            OutlinedTextField(
                value,
                { value = it.trim() },
                singleLine = true,
                isError = !valid(value),
                shape = RowShape,
                textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = FontFamily.Monospace),
                keyboardOptions = KeyboardOptions(keyboardType = keyboard),
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { Button(onClick = { onResult(value) }, enabled = valid(value)) { Text(stringResource(R.string.action_save)) } },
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
        icon = { DialogIcon(Icons.Outlined.Password) },
        title = { Text(stringResource(R.string.password_title), fontWeight = FontWeight.SemiBold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.password_text, MIN_PASSWORD), style = MaterialTheme.typography.bodyMedium)
                OutlinedTextField(
                    password, { password = it }, singleLine = true, label = { Text(stringResource(R.string.label_password)) },
                    shape = RowShape, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
                OutlinedTextField(
                    confirm, { confirm = it }, singleLine = true, label = { Text(stringResource(R.string.label_password_again)) },
                    isError = confirm.isNotEmpty() && !same,
                    shape = RowShape, modifier = Modifier.fillMaxWidth(),
                    visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                )
            }
        },
        confirmButton = { Button(onClick = { onDone(password) }, enabled = longEnough && same) { Text(stringResource(R.string.action_save)) } },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text(stringResource(R.string.action_cancel)) } },
    )
}
