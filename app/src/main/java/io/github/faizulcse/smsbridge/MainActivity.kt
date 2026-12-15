package io.github.faizulcse.smsbridge

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.format.DateFormat
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The bridge was on when the app was last used (the process was killed since): turn it back on.
        val prefs = Prefs(this)
        if (prefs.wanted && BridgeService.instance == null && BridgeService.missingBluetoothPermissions(this).isEmpty()) {
            BridgeService.start(this)
        }
        setContent { AppTheme { Surface(Modifier.fillMaxSize()) { Screen() } } }
        debugTestTrigger(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        debugTestTrigger(intent)
    }

    /** Debug builds only, for automated checks: adb shell am start -n <pkg>/.MainActivity --ez sendTest true */
    private fun debugTestTrigger(intent: Intent?) {
        if (!BuildConfig.DEBUG || intent?.getBooleanExtra("sendTest", false) != true) return
        intent.removeExtra("sendTest")
        val body = intent.getStringExtra("body") ?: "Test code 123456"
        BridgeService.instance?.submit(Sms("SMS Bridge", body, System.currentTimeMillis()), test = true)
    }
}

@Composable
private fun AppTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

private fun granted(context: Context, p: String) = ContextCompat.checkSelfPermission(context, p) == PackageManager.PERMISSION_GRANTED

/** Runtime permissions still missing, with why each is needed. */
private fun missingPermissions(context: Context): List<Pair<String, String>> = buildList {
    if (!granted(context, Manifest.permission.RECEIVE_SMS)) add(Manifest.permission.RECEIVE_SMS to "Receive SMS: to read messages as they arrive")
    if (Build.VERSION.SDK_INT >= 31) {
        if (!granted(context, Manifest.permission.BLUETOOTH_ADVERTISE)) add(Manifest.permission.BLUETOOTH_ADVERTISE to "Nearby devices (advertise): so computers find the phone")
        if (!granted(context, Manifest.permission.BLUETOOTH_CONNECT)) add(Manifest.permission.BLUETOOTH_CONNECT to "Nearby devices (connect): to talk to the computer")
    }
    if (Build.VERSION.SDK_INT >= 33 && !granted(context, Manifest.permission.POST_NOTIFICATIONS)) {
        add(Manifest.permission.POST_NOTIFICATIONS to "Notifications: the running notice and approval prompts")
    }
}

private val isXiaomi = Build.MANUFACTURER.equals("Xiaomi", true) || Build.BRAND.equals("Redmi", true) || Build.BRAND.equals("POCO", true)

private fun tryStart(context: Context, vararg intents: Intent) {
    for (i in intents) {
        if (runCatching { context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
}

private fun appDetails(context: Context) =
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))

@SuppressLint("MissingPermission")
@Composable
private fun Screen() {
    val context = LocalContext.current
    val state by Bridge.state.collectAsState()
    val prefs = remember { Prefs(context) }
    // Bumped on resume and after permission answers, so the checks below are read again.
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { tick++ }
    val enableBt = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { tick++ }

    val missing = remember(tick) { missingPermissions(context) }
    val btReady = missing.none { it.first.startsWith("android.permission.BLUETOOTH") }
    val adapter = remember { context.getSystemService(BluetoothManager::class.java).adapter }
    val btOn = remember(tick, state.bluetoothOn) { adapter?.isEnabled == true }
    val btName = remember(tick, btOn) { if (btReady) runCatching { adapter?.name }.getOrNull() else null }
    val batteryExempt = remember(tick) {
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("SMS Bridge", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Text("Passes this phone's SMS to computers over Bluetooth LE.", style = MaterialTheme.typography.bodyMedium)
        }

        item {
            Section("Status") {
                val listening = state.clients.filter { it.subscribed && it.approved }
                Line("Bluetooth", if (btOn) "on" + (btName?.let { " · shown as \"$it\"" } ?: "") else "off")
                Line("Bridge", if (state.running) "running" else "stopped")
                if (state.running) {
                    Line("Advertising", if (state.advertising) "yes" else "no")
                    Line("Computers", if (listening.isEmpty()) "none yet" else listening.joinToString { it.name })
                }
                Line("Sent", "${state.sent}" + if (state.queued > 0) " · ${state.queued} waiting" else "")
                if (state.missedWhileStopped > 0) Line("Missed while stopped", "${state.missedWhileStopped}")
                state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                Spacer(Modifier.padding(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!btOn) {
                        Button(onClick = { enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }, enabled = btReady) {
                            Text("Turn on Bluetooth")
                        }
                    }
                    if (state.running) {
                        OutlinedButton(onClick = { BridgeService.stop(context) }) { Text("Stop") }
                        Button(onClick = {
                            BridgeService.instance?.submit(Sms("SMS Bridge", "Test code 123456", System.currentTimeMillis()), test = true)
                        }) { Text("Send a test SMS") }
                    } else {
                        Button(onClick = { BridgeService.start(context) }, enabled = btReady) {
                            Text("Start")
                        }
                    }
                }
            }
        }

        if (missing.isNotEmpty() || !batteryExempt) {
            item {
                Section("Permissions") {
                    missing.forEach { (_, why) -> Text("• $why") }
                    if (missing.isNotEmpty()) {
                        Button(onClick = { askPermissions.launch(missing.map { it.first }.toTypedArray()) }) { Text("Grant") }
                        OutlinedButton(onClick = { tryStart(context, appDetails(context)) }) { Text("Open app settings") }
                    }
                    if (!batteryExempt) {
                        Text("• Battery optimisation is on: Android may stop the bridge with the screen off.")
                        @SuppressLint("BatteryLife")
                        val req = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))
                        OutlinedButton(onClick = { tryStart(context, req, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }) {
                            Text("Don't optimise")
                        }
                    }
                }
            }
        }

        if (isXiaomi) {
            item {
                Section("Xiaomi / Redmi settings") {
                    Text("MIUI and HyperOS add their own limits. Set each once:")
                    Text("1. Autostart: on, so SMS reach the app.")
                    OutlinedButton(onClick = {
                        tryStart(
                            context,
                            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                            appDetails(context),
                        )
                    }) { Text("Autostart") }
                    Text("2. Other permissions: allow \"Service SMS\" / \"Read SMS notifications\" if listed (OTP messages are often service SMS).")
                    OutlinedButton(onClick = {
                        tryStart(
                            context,
                            Intent("miui.intent.action.APP_PERM_EDITOR").setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity").putExtra("extra_pkgname", context.packageName),
                            Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", context.packageName),
                            appDetails(context),
                        )
                    }) { Text("Other permissions") }
                    Text("3. Battery saver: \"No restrictions\" (App info → Battery saver).")
                    OutlinedButton(onClick = {
                        tryStart(
                            context,
                            Intent("miui.intent.action.HIDDEN_APPS_CONFIG_ACTIVITY").putExtra("package_name", context.packageName).putExtra("package_label", "SMS Bridge"),
                            appDetails(context),
                        )
                    }) { Text("Battery saver") }
                    Text("4. Lock the app in Recents (long-press its card → lock) so cleaning does not close it.")
                }
            }
        }

        item { Computers(state, prefs) }
        item { FilterSection(prefs) }

        item {
            Section("Recent") {
                if (state.recent.isEmpty()) Text("Nothing yet. The text of messages is never shown or kept.")
                state.recent.forEach { r ->
                    Row(Modifier.fillMaxWidth()) {
                        Text(DateFormat.getTimeFormat(context).format(Date(r.at)), Modifier.width(64.dp), style = MaterialTheme.typography.bodySmall)
                        Column {
                            Text(r.from, fontWeight = FontWeight.Medium)
                            Text(r.status, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        item {
            Text("Version ${BuildConfig.VERSION_NAME} · protocol ${Protocol.VERSION}", style = MaterialTheme.typography.bodySmall)
        }
    }

    state.asking.firstOrNull()?.let { c ->
        var name by remember(c.address) { mutableStateOf(c.name) }
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Send SMS to this computer?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${c.address} wants to receive every SMS this phone gets while the bridge runs. Allow only your own computer.")
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.take(60) },
                        label = { Text("Name it (e.g. Work MacBook)") },
                        singleLine = true,
                    )
                }
            },
            confirmButton = { TextButton(onClick = { BridgeService.instance?.approve(c.address, true, name) }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { BridgeService.instance?.approve(c.address, false) }) { Text("Deny") } },
        )
    }
}

@Composable
private fun Computers(state: BridgeState, prefs: Prefs) {
    var removed by remember { mutableIntStateOf(0) }
    // Read again when computers come, go or are named, and after Remove.
    val approved = remember(state.clients, state.asking, removed) { prefs.approved }
    var requirePairing by remember { mutableStateOf(prefs.requirePairing) }
    Section("Computers") {
        val connected = state.clients
        if (connected.isEmpty()) Text("None connected.")
        connected.forEach { c ->
            val what = when {
                !c.subscribed -> "connected"
                c.approved -> "receiving SMS"
                else -> "waiting for approval"
            }
            Text("${c.name} · $what", fontWeight = FontWeight.Medium)
            Text("${c.address} · MTU ${c.mtu}", style = MaterialTheme.typography.bodySmall)
        }
        if (approved.isNotEmpty()) {
            Text("Approved", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            approved.forEach { (address, name) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(name)
                        if (name != address) Text(address, style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = {
                        BridgeService.instance?.forget(address) ?: prefs.forget(address)
                        removed++
                    }) { Text("Remove") }
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Require Bluetooth pairing")
                Text("Subscribing needs an encrypted, paired link.", style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = requirePairing, onCheckedChange = {
                requirePairing = it
                prefs.requirePairing = it
                BridgeService.instance?.restartBle()
            })
        }
    }
}

@Composable
private fun FilterSection(prefs: Prefs) {
    var filter by remember { mutableStateOf(prefs.filter) }
    Section("Filter") {
        Text("By default every SMS is passed on.", style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(
            value = filter.senders,
            onValueChange = { filter = filter.copy(senders = it); prefs.filter = filter },
            label = { Text("Only senders containing (comma-separated)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Only messages with a 4–8 digit code", Modifier.weight(1f))
            Switch(checked = filter.codesOnly, onCheckedChange = { filter = filter.copy(codesOnly = it); prefs.filter = filter })
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun Line(label: String, value: String) {
    Row {
        Text(label, Modifier.width(140.dp), style = MaterialTheme.typography.bodyMedium)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
    }
}
