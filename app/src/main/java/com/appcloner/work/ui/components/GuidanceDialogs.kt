package com.appcloner.work.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.appcloner.work.data.model.AppInfo
import com.appcloner.work.data.model.ClonedAppInfo
import com.appcloner.work.data.model.ClonerError
import com.appcloner.work.data.model.IpAssignmentMode
import com.appcloner.work.data.model.OrbotStatus
import com.appcloner.work.data.model.ProxyProtocol
import com.appcloner.work.ui.state.CustomProxyInputState

@Composable
fun ClonerErrorGuidanceDialog(
    error: ClonerError,
    onDismiss: () -> Unit,
    onOpenUnknownSourcesSettings: () -> Unit,
    onRetryClone: (String) -> Unit,
) {
    val icon = when (error) {
        is ClonerError.OperationFailed -> Icons.Rounded.ErrorOutline
        else -> Icons.Rounded.WarningAmber
    }

    val steps: List<String> = when (error) {
        is ClonerError.OperationFailed -> error.troubleshootingSteps
        is ClonerError.UnknownSourcesPermissionRequired -> listOf(
            "Tap 'Open Install Settings' below and enable 'Allow from this source' for App Cloner.",
            "Return here and tap Retry Clone.",
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
            )
        },
        title = { Text(text = error.title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = error.message,
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (steps.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "How to resolve:",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    steps.forEachIndexed { index, step ->
                        Text(
                            text = "${index + 1}. $step",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        },
        confirmButton = {
            when (error) {
                is ClonerError.UnknownSourcesPermissionRequired -> {
                    Button(onClick = {
                        onDismiss()
                        onOpenUnknownSourcesSettings()
                    }) {
                        Text("Open Install Settings")
                    }
                }

                is ClonerError.OperationFailed -> {
                    TextButton(onClick = onDismiss) {
                        Text("Got It")
                    }
                }
            }
        },
        dismissButton = {
            if (error is ClonerError.UnknownSourcesPermissionRequired) {
                val pkg = error.pendingPackageName
                if (pkg != null) {
                    TextButton(onClick = { onRetryClone(pkg) }) {
                        Text("Retry")
                    }
                } else {
                    TextButton(onClick = onDismiss) {
                        Text("Close")
                    }
                }
            }
        },
    )
}

@Composable
fun UninstallConfirmDialog(
    app: ClonedAppInfo,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.DeleteOutline,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
            )
        },
        title = { Text("Uninstall ${app.appName}?") },
        text = {
            Text(
                text = "This removes clone ${app.packageName} and its data from your device. Your original app and any other clones remain untouched.",
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
            ) {
                Text("Uninstall")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun CloneOptionsDialog(
    app: AppInfo,
    cloneCount: Int,
    customLabel: String,
    autoAssignIp: Boolean,
    selectedMode: IpAssignmentMode,
    customProxyInput: CustomProxyInputState,
    orbotStatus: OrbotStatus,
    onUpdateCloneCount: (Int) -> Unit,
    onUpdateCustomLabel: (String) -> Unit,
    onToggleAutoAssign: (Boolean) -> Unit,
    onSelectMode: (IpAssignmentMode) -> Unit,
    onUpdateCustomHost: (String) -> Unit,
    onUpdateCustomPort: (String) -> Unit,
    onUpdateCustomProtocol: (ProxyProtocol) -> Unit,
    onUpdateCustomUsername: (String) -> Unit,
    onUpdateCustomPassword: (String) -> Unit,
    onConfirmClone: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.ContentCopy,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text("Clone ${app.appName}") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "${app.packageName} • Existing clones: ${app.cloneCount}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Clones to Create",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Creates standalone copies on Main Profile",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            FilledTonalIconButton(
                                onClick = { onUpdateCloneCount(cloneCount - 1) },
                                enabled = cloneCount > 1,
                            ) {
                                Icon(Icons.Rounded.Remove, contentDescription = "Decrease count")
                            }
                            Text(
                                text = cloneCount.toString(),
                                style = MaterialTheme.typography.titleLarge,
                            )
                            FilledTonalIconButton(
                                onClick = { onUpdateCloneCount(cloneCount + 1) },
                                enabled = cloneCount < 20,
                            ) {
                                Icon(Icons.Rounded.Add, contentDescription = "Increase count")
                            }
                        }
                    }
                }

                OutlinedTextField(
                    value = customLabel,
                    onValueChange = onUpdateCustomLabel,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Custom Name (optional)") },
                    placeholder = {
                        Text("${app.appName} #${app.cloneCount + 1}")
                    },
                    shape = RoundedCornerShape(12.dp),
                )

                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Pin Static IP per Clone",
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Text(
                                text = "Locks 1 unique IP forever (never auto-rotates)",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = autoAssignIp,
                            onCheckedChange = onToggleAutoAssign,
                        )
                    }
                }

                if (autoAssignIp) {
                    IpModeOptionCard(
                        title = "Static Free IP (Auto-Pinned)",
                        subtitle = "Picks an unused free SOCKS5/HTTP IP & locks it permanently to this clone",
                        selected = selectedMode == IpAssignmentMode.STATIC_FREE_PROXY,
                        onClick = { onSelectMode(IpAssignmentMode.STATIC_FREE_PROXY) },
                    )

                    IpModeOptionCard(
                        title = "Custom Static Proxy (100% Permanent)",
                        subtitle = "Enter your own static SOCKS5/HTTP proxy (host:port + optional auth)",
                        selected = selectedMode == IpAssignmentMode.CUSTOM_STATIC_PROXY,
                        onClick = { onSelectMode(IpAssignmentMode.CUSTOM_STATIC_PROXY) },
                    )

                    if (selectedMode == IpAssignmentMode.CUSTOM_STATIC_PROXY) {
                        CustomProxyFields(
                            state = customProxyInput,
                            onHostChange = onUpdateCustomHost,
                            onPortChange = onUpdateCustomPort,
                            onProtocolChange = onUpdateCustomProtocol,
                            onUsernameChange = onUpdateCustomUsername,
                            onPasswordChange = onUpdateCustomPassword,
                        )
                    }

                    val orbotStateLabel = when {
                        orbotStatus.isRunning -> "Orbot running (127.0.0.1:9050)"
                        orbotStatus.isInstalled -> "Orbot installed (tap to start)"
                        else -> "Orbot not installed"
                    }
                    IpModeOptionCard(
                        title = "Tor Isolated IP (Orbot)",
                        subtitle = "$orbotStateLabel • Unique IsolateSOCKSAuth per clone",
                        selected = selectedMode == IpAssignmentMode.TOR_ORBOT,
                        onClick = { onSelectMode(IpAssignmentMode.TOR_ORBOT) },
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirmClone) {
                Text(if (cloneCount == 1) "Clone App" else "Create $cloneCount Clones")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun CustomProxyFields(
    state: CustomProxyInputState,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onProtocolChange: (ProxyProtocol) -> Unit,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.protocol == ProxyProtocol.SOCKS5,
                onClick = { onProtocolChange(ProxyProtocol.SOCKS5) },
                label = { Text("SOCKS5") },
            )
            FilterChip(
                selected = state.protocol == ProxyProtocol.HTTP,
                onClick = { onProtocolChange(ProxyProtocol.HTTP) },
                label = { Text("HTTP") },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = state.host,
                onValueChange = onHostChange,
                label = { Text("Host / IP") },
                singleLine = true,
                modifier = Modifier.weight(2f),
                shape = RoundedCornerShape(10.dp),
            )
            OutlinedTextField(
                value = state.port,
                onValueChange = onPortChange,
                label = { Text("Port") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = state.username,
                onValueChange = onUsernameChange,
                label = { Text("Username (opt)") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
            )
            OutlinedTextField(
                value = state.password,
                onValueChange = onPasswordChange,
                label = { Text("Password (opt)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(10.dp),
            )
        }
    }
}

@Composable
fun CustomStaticProxyDialog(
    app: ClonedAppInfo,
    state: CustomProxyInputState,
    onHostChange: (String) -> Unit,
    onPortChange: (String) -> Unit,
    onProtocolChange: (ProxyProtocol) -> Unit,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onSaveAndVerify: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = { Text("Pin Static Proxy • ${app.appName}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Enter a dedicated static SOCKS5 or HTTP proxy to lock this clone's IP permanently.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                CustomProxyFields(
                    state = state,
                    onHostChange = onHostChange,
                    onPortChange = onPortChange,
                    onProtocolChange = onProtocolChange,
                    onUsernameChange = onUsernameChange,
                    onPasswordChange = onPasswordChange,
                )
            }
        },
        confirmButton = {
            Button(onClick = onSaveAndVerify) {
                Text("Verify & Pin IP")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
fun StaticIpOfflineDialog(
    app: ClonedAppInfo,
    onRetrySameIp: () -> Unit,
    onReplaceSameCountry: () -> Unit,
    onEnterCustomProxy: () -> Unit,
    onDismiss: () -> Unit,
) {
    val ip = app.ipAssignment
    val cc = ip?.countryCode ?: "??"
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
            )
        },
        title = { Text("Pinned Static IP Unreachable") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "${app.appName}'s pinned static IP (${ip?.externalIp ?: "Unknown"} • $cc) is currently offline or timed out.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Launch was paused to protect your account from sudden IP/country changes or real-IP leaks.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = onReplaceSameCountry,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        if (cc != "??") "Replace with Same-Country ($cc) IP" else "Assign New Free Static IP",
                    )
                }
                OutlinedButton(
                    onClick = onEnterCustomProxy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("Set Custom Static Proxy (Permanent)")
                }
            }
        },
        confirmButton = {
            Button(onClick = onRetrySameIp) {
                Text("Retry Same IP")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        },
    )
}

@Composable
private fun IpModeOptionCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = selected, onClick = onClick)
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun OrbotSetupDialog(
    orbotStatus: OrbotStatus,
    onOpenOrbotOrInstall: () -> Unit,
    onUseStaticFreeProxyInstead: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
            )
        },
        title = {
            Text(
                if (orbotStatus.isInstalled) {
                    "Start Orbot Tor Proxy"
                } else {
                    "Install Orbot for Free Tor IPs"
                },
            )
        },
        text = {
            Text(
                text = if (orbotStatus.isInstalled) {
                    "Orbot is installed, but its local SOCKS5 proxy (127.0.0.1:9050) is not listening yet. Open Orbot, tap Connect, then return here."
                } else {
                    "Tor Isolated IP mode routes each cloned app through Orbot (127.0.0.1:9050) using separate SOCKS5 auth credentials so each clone gets its own free Tor exit IP."
                },
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(onClick = onOpenOrbotOrInstall) {
                Text(if (orbotStatus.isInstalled) "Open Orbot" else "Install Orbot")
            }
        },
        dismissButton = {
            TextButton(onClick = onUseStaticFreeProxyInstead) {
                Text("Use Static Free IP")
            }
        },
    )
}
