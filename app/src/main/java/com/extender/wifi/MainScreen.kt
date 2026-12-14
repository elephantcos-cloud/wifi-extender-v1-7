package com.extender.wifi

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

@Composable
fun MainScreen(vm: ExtenderViewModel) {
    val context = LocalContext.current
    val state by vm.state.collectAsState()
    val client by vm.clientState.collectAsState()
    val env by vm.env.collectAsState()
    val saved by vm.savedConfig.collectAsState()
    var tab by remember { mutableIntStateOf(0) }
    var scanning by remember { mutableStateOf(false) }
    var pendingConfig by remember { mutableStateOf<ExtenderConfig?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        vm.refreshEnv()
        if (vm.env.value.permissionOk) vm.start()
    }

    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) scanning = true else vm.reportClientError("Camera permission is needed to scan the QR code")
    }

    val vpnLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val config = pendingConfig
        pendingConfig = null
        if (result.resultCode == Activity.RESULT_OK && config != null) {
            vm.connect(config)
        } else {
            vm.reportClientError("VPN permission is needed to share the internet")
        }
    }

    val beginConnect: (ExtenderConfig) -> Unit = { config ->
        val intent = VpnService.prepare(context)
        if (intent == null) {
            vm.connect(config)
        } else {
            pendingConfig = config
            vpnLauncher.launch(intent)
        }
    }

    val openBatterySettings: () -> Unit = {
        try {
            context.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:" + context.packageName))
            )
        } catch (e: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
            }
        }
    }

    val openAutoStart: () -> Unit = { OemSettings.open(context) }

    val openAppSetting: (String) -> Unit = { action ->
        val uri = Uri.parse("package:" + context.packageName)
        try {
            context.startActivity(Intent(action).setData(uri))
        } catch (e: Exception) {
            try {
                context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).setData(uri))
            } catch (_: Exception) {
            }
        }
    }

    val manualConnect: (String) -> Unit = { pass ->
        if (pass.length !in 8..63) {
            vm.reportClientError("Password must be 8 to 63 characters")
        } else {
            beginConnect(
                ExtenderConfig(Prefs.NETWORK_NAME, pass, "192.168.49.1", Prefs.PROXY_PORT, Prefs.DNS_PORT)
            )
        }
    }

    BackHandler(enabled = scanning) { scanning = false }

    if (scanning) {
        QrScannerScreen(
            onResult = { text ->
                scanning = false
                val config = ExtenderConfig.parse(text)
                if (config == null) {
                    vm.reportClientError("This is not an Extender QR code")
                } else {
                    beginConnect(config)
                }
            },
            onClose = { scanning = false }
        )
    } else {
        Scaffold { padding ->
            Column(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
            ) {
                Text(
                    text = "Wi-Fi Extender",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 8.dp)
                )
                TabRow(selectedTabIndex = tab) {
                    Tab(selected = tab == 0, onClick = { tab = 0 }, text = { Text("Extender") })
                    Tab(selected = tab == 1, onClick = { tab = 1 }, text = { Text("Connect") })
                }
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (tab == 0) {
                        ExtenderTab(
                            state = state,
                            env = env,
                            onStart = {
                                vm.refreshEnv()
                                if (vm.env.value.permissionOk) {
                                    vm.start()
                                } else {
                                    permissionLauncher.launch(PermissionUtil.required())
                                }
                            },
                            onStop = { vm.stop() }
                        )
                    } else {
                        ClientTab(
                            client = client,
                            saved = saved,
                            onScan = {
                                if (PermissionUtil.hasCamera(context)) {
                                    scanning = true
                                } else {
                                    cameraLauncher.launch(Manifest.permission.CAMERA)
                                }
                            },
                            onReconnect = { beginConnect(it) },
                            onManualConnect = manualConnect,
                            onDisconnect = { vm.disconnect() }
                        )
                    }
                    BackgroundCard(
                        env = env,
                        onBattery = openBatterySettings,
                        onOverlay = { openAppSetting(Settings.ACTION_MANAGE_OVERLAY_PERMISSION) },
                        onData = { openAppSetting(Settings.ACTION_IGNORE_BACKGROUND_DATA_RESTRICTIONS_SETTINGS) },
                        onAutoStart = openAutoStart
                    )
                }
            }
        }
    }
}

// ------------------------------------------------------------------ extender

@Composable
private fun ExtenderTab(
    state: ExtenderUiState,
    env: EnvStatus,
    onStart: () -> Unit,
    onStop: () -> Unit
) {
    val running = state.phase == Phase.RUNNING
    val starting = state.phase == Phase.STARTING

    StatusLine(
        active = running,
        text = when (state.phase) {
            Phase.RUNNING -> "Running"
            Phase.STARTING -> "Starting…"
            Phase.ERROR -> "Problem"
            Phase.STOPPED -> "Stopped"
        }
    )

    if (!env.hasP2p) WarningCard("This phone does not support Wi-Fi Direct.")
    if (!env.wifiOn) WarningCard("Turn on Wi-Fi and connect to your router first.")
    if (!env.locationOn) WarningCard("Turn on Location (GPS). Wi-Fi Direct needs it.")
    if (state.message.isNotEmpty()) {
        Text(
            text = state.message,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold
        )
    }

    if (starting) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
            Text("Cancel")
        }
    } else if (running) {
        if (state.gatewayIp.isNotEmpty()) QrCard(state)
        SpeedRow(down = state.speedDown, up = state.speedUp)
        OutlinedCard(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                InfoRow("Network", state.groupName, true)
                InfoRow("Password", state.passphrase, true)
                InfoRow("Connected phones", state.clients.toString(), false)
                InfoRow(
                    "Internet from",
                    if (state.upstream.isEmpty()) "Not connected to router" else "Wi-Fi (${state.upstream})",
                    false
                )
            }
        }
        OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
            Text("Stop")
        }
    } else {
        Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
            Icon(
                painter = painterResource(R.drawable.ic_power),
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("Start Extender")
        }
    }
}

@Composable
private fun QrCard(state: ExtenderUiState) {
    val config = remember(state.groupName, state.passphrase, state.gatewayIp, state.proxyPort, state.dnsPort) {
        ExtenderConfig(state.groupName, state.passphrase, state.gatewayIp, state.proxyPort, state.dnsPort)
    }
    val payload = config.toUriString()
    val bitmap = remember(payload) { QrUtil.bitmap(payload).asImageBitmap() }
    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Scan on the other phone",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            Image(
                bitmap = bitmap,
                contentDescription = "QR code",
                modifier = Modifier
                    .size(300.dp)
                    .background(Color.White)
            )
        }
    }
}

// -------------------------------------------------------------------- client

@Composable
private fun ClientTab(
    client: ClientUiState,
    saved: ExtenderConfig?,
    onScan: () -> Unit,
    onReconnect: (ExtenderConfig) -> Unit,
    onManualConnect: (String) -> Unit,
    onDisconnect: () -> Unit
) {
    var manualPass by remember { mutableStateOf(saved?.pass ?: "") }
    val connected = client.phase == ClientPhase.CONNECTED
    val connecting = client.phase == ClientPhase.CONNECTING

    StatusLine(
        active = connected,
        text = when (client.phase) {
            ClientPhase.CONNECTED -> "Connected"
            ClientPhase.CONNECTING -> "Connecting…"
            ClientPhase.ERROR -> "Not connected"
            ClientPhase.STOPPED -> "Not connected"
        }
    )

    if (client.message.isNotEmpty()) {
        Text(
            text = client.message,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold
        )
    }

    if (connecting) {
        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
            Text("Cancel")
        }
    } else if (connected) {
        SpeedRow(down = client.speedDown, up = client.speedUp)
        Text(
            text = "Open connections: ${client.sessions}  |  DNS answered: udp ${client.dnsUdp}, tcp ${client.dnsTcp}, failed ${client.dnsFail}",
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            text = "Extender link: ${checkText(client.linkMs)}  |  Internet: ${checkText(client.internetMs)}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold
        )
        OutlinedButton(onClick = onDisconnect, modifier = Modifier.fillMaxWidth()) {
            Text("Disconnect")
        }
    } else {
        Button(onClick = onScan, modifier = Modifier.fillMaxWidth()) {
            Icon(
                painter = painterResource(R.drawable.ic_scan),
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Text("Scan QR code")
        }
        if (saved != null) {
            OutlinedButton(onClick = { onReconnect(saved) }, modifier = Modifier.fillMaxWidth()) {
                Text("Reconnect to last Extender")
            }
        }
        OutlinedTextField(
            value = manualPass,
            onValueChange = { manualPass = it },
            label = { Text("Extender password") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedButton(
            onClick = { onManualConnect(manualPass.trim()) },
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Connect with password")
        }
    }
}

private fun checkText(ms: Long): String = when {
    ms == 0L -> "checking…"
    ms < 0L -> "FAILED"
    else -> "$ms ms"
}

// ------------------------------------------------------------------- shared

@Composable
private fun StatusLine(active: Boolean, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Spacer(
            modifier = Modifier
                .size(12.dp)
                .then(
                    if (active) Modifier.background(Color.Black, CircleShape)
                    else Modifier.border(2.dp, Color.Black, CircleShape)
                )
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
private fun SpeedRow(down: Long, up: Long) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        MetricCard(R.drawable.ic_arrow_down, "Download", formatSpeed(down), Modifier.weight(1f))
        MetricCard(R.drawable.ic_arrow_up, "Upload", formatSpeed(up), Modifier.weight(1f))
    }
}

@Composable
private fun MetricCard(icon: Int, label: String, value: String, modifier: Modifier) {
    OutlinedCard(modifier = modifier) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    painter = painterResource(icon),
                    contentDescription = null,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text(text = label, style = MaterialTheme.typography.labelMedium)
            }
            Text(
                text = value,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

@Composable
private fun BackgroundCard(
    env: EnvStatus,
    onBattery: () -> Unit,
    onOverlay: () -> Unit,
    onData: () -> Unit,
    onAutoStart: () -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                text = "Keep running in background",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold
            )
            OutlinedButton(onClick = onBattery, enabled = !env.batteryOk, modifier = Modifier.fillMaxWidth()) {
                Text(if (env.batteryOk) "✓ Unrestricted battery" else "Allow unrestricted battery use")
            }
            OutlinedButton(onClick = onOverlay, modifier = Modifier.fillMaxWidth()) {
                Text(if (env.overlayOk) "✓ Display over other apps" else "Allow display over other apps")
            }
            OutlinedButton(onClick = onData, modifier = Modifier.fillMaxWidth()) {
                Text(if (env.dataOk) "Unrestricted data settings" else "Allow unrestricted data")
            }
            OutlinedButton(onClick = onAutoStart, modifier = Modifier.fillMaxWidth()) {
                Text("Open auto-start settings")
            }
        }
    }
}

@Composable
private fun WarningCard(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(12.dp)
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, copyable: Boolean) {
    val clipboard = LocalClipboardManager.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, style = MaterialTheme.typography.labelMedium)
            Text(
                text = value.ifEmpty { "-" },
                style = MaterialTheme.typography.titleMedium,
                fontFamily = FontFamily.Monospace
            )
        }
        if (copyable && value.isNotEmpty()) {
            IconButton(onClick = { clipboard.setText(AnnotatedString(value)) }) {
                Icon(
                    painter = painterResource(R.drawable.ic_copy),
                    contentDescription = "Copy",
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}
