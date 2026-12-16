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
import androidx.compose.foundation.background
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay
import java.util.Date

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // The bridge was on when the app was last used (the process was killed since): turn it back on.
        val prefs = Prefs(this)
        if (prefs.wanted && BridgeService.instance == null && (!prefs.connectOver.bluetooth || BridgeService.missingBluetoothPermissions(this).isEmpty())) {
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
        if (!BuildConfig.DEBUG || intent == null) return
        // Debug builds only: --ez openPairing true opens Wi-Fi pairing and logs the code (for scripted checks).
        if (intent.getBooleanExtra("openPairing", false)) {
            intent.removeExtra("openPairing")
            BridgeService.instance?.openPairing()
            android.util.Log.i("SmsBridge", "debug: pairing code ${Bridge.state.value.pairing?.code}, check ${Bridge.state.value.checkCode}")
        }
        if (!intent.getBooleanExtra("sendTest", false)) return
        intent.removeExtra("sendTest")
        val body = intent.getStringExtra("body") ?: TEST_BODY
        BridgeService.instance?.submit(Sms(TEST_FROM, body, System.currentTimeMillis()), test = true)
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
private fun missingPermissions(context: Context, transport: Transport): List<Pair<String, String>> = buildList {
    if (!granted(context, Manifest.permission.RECEIVE_SMS)) add(Manifest.permission.RECEIVE_SMS to "Receive SMS: to read messages as they arrive")
    // Bluetooth permissions only when Connect over uses Bluetooth.
    if (Build.VERSION.SDK_INT >= 31 && transport.bluetooth) {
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

    var transport by remember { mutableStateOf(prefs.connectOver) }
    val missing = remember(tick, transport) { missingPermissions(context, transport) }
    val btReady = missing.none { it.first.startsWith("android.permission.BLUETOOTH") }
    val adapter = remember { context.getSystemService(BluetoothManager::class.java).adapter }
    val btOn = remember(tick, state.bluetoothOn) { adapter?.isEnabled == true }
    val btName = remember(tick, btOn) { if (btReady) runCatching { adapter?.name }.getOrNull() else null }
    val batteryExempt = remember(tick) {
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)
    }
    // Send a test SMS opens a preview first; nothing is sent until Send.
    var testPreview by remember { mutableStateOf(false) }
    if (testPreview) TestSmsDialog(state, onDismiss = { testPreview = false })
    state.pairing?.let { PairingDialog(state, it) }

    // The title stays at the top; the cards scroll under it.
    Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)) {
            Text("SMS Bridge", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Text("Passes this phone's SMS to your computers over Wi-Fi or Bluetooth LE.", style = MaterialTheme.typography.bodyMedium)
        }
        LazyColumn(
            modifier = Modifier.fillMaxWidth().weight(1f),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { ConnectionStatus(state, btOn) }

            item {
                Section("Connect over") {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Transport.entries.forEach { t ->
                            FilterChip(
                                selected = transport == t,
                                onClick = {
                                    transport = t
                                    BridgeService.instance?.applyTransport(t) ?: run { prefs.connectOver = t }
                                },
                                label = { Text(t.label + if (t == Transport.WIFI) " (default)" else "") },
                                leadingIcon = if (transport == t) ({ Text("✓") }) else null,
                            )
                        }
                    }
                    Text(
                        "One at a time. " + when (transport) {
                            Transport.WIFI -> "Computers on the same Wi-Fi network pair once with a code. No Bluetooth needed."
                            Transport.BLUETOOTH -> "Computers nearby connect over Bluetooth LE (Chrome or Edge, from the dashboard)."
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            item {
                Section("Status") {
                    val listening = state.clients.filter { it.subscribed && it.approved }
                    Line("Bridge", if (state.running) "running · ${state.transport.label}" else "stopped")
                    if (transport.wifi) {
                        Line(
                            "Wi-Fi",
                            when {
                                !state.running -> "starts with the bridge"
                                !state.onWifi -> "not on a Wi-Fi network"
                                state.wifiListening -> state.wifiAddress ?: "listening"
                                else -> "starting…"
                            },
                        )
                        if (state.running) state.checkCode?.let { Line("Check code", it) }
                    }
                    if (transport.bluetooth) {
                        Line("Bluetooth", if (btOn) "on" + (btName?.let { " · shown as \"$it\"" } ?: "") else "off")
                        if (state.running) Line("Advertising", if (state.advertising) "yes" else "no")
                    }
                    if (state.running) Line("Computers", if (listening.isEmpty()) "none yet" else listening.joinToString { it.name + if (it.wifi) " (Wi-Fi)" else " (Bluetooth)" })
                    Line("Sent", "${state.sent}" + if (state.queued > 0) " · ${state.queued} waiting" else "")
                    if (state.missedWhileStopped > 0) Line("Missed while stopped", "${state.missedWhileStopped}")
                    state.problem?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Spacer(Modifier.padding(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (!btOn && transport.bluetooth) {
                            Button(onClick = { enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) }, enabled = btReady) {
                                Text("Turn on Bluetooth")
                            }
                        }
                        if (state.running) {
                            OutlinedButton(onClick = { BridgeService.stop(context) }) { Text("Stop") }
                            Button(onClick = { testPreview = true }) { Text("Send a test SMS") }
                        } else {
                            Button(onClick = { BridgeService.start(context) }, enabled = btReady || !transport.bluetooth) {
                                Text("Start")
                            }
                        }
                    }
                    if (state.running && state.transport.wifi) {
                        OutlinedButton(onClick = { BridgeService.instance?.openPairing() }, enabled = state.wifiListening && state.onWifi) {
                            Text("Pair a computer over Wi-Fi")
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

            item {
                // Many phone makers stop apps in the background; the shortcuts open Xiaomi's own screens on Xiaomi,
                // App info elsewhere.
                FoldSection("Phone settings", "set once") {
                    Text("Many phones (Xiaomi, Samsung, OnePlus, Oppo, Vivo, Huawei…) stop apps in the background. Set each once:")
                    Text("1. Autostart or background start: allowed, so SMS reach the app.")
                    OutlinedButton(onClick = {
                        if (isXiaomi) {
                            tryStart(
                                context,
                                Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
                                appDetails(context),
                            )
                        } else {
                            tryStart(context, appDetails(context))
                        }
                    }) { Text(if (isXiaomi) "Autostart" else "App info") }
                    Text("2. Battery: \"Unrestricted\" or \"No restrictions\" (App info → Battery).")
                    OutlinedButton(onClick = {
                        if (isXiaomi) {
                            tryStart(
                                context,
                                Intent("miui.intent.action.HIDDEN_APPS_CONFIG_ACTIVITY").putExtra("package_name", context.packageName).putExtra("package_label", "SMS Bridge"),
                                appDetails(context),
                            )
                        } else {
                            tryStart(context, Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetails(context))
                        }
                    }) { Text("Battery") }
                    if (isXiaomi) {
                        Text("3. Other permissions: allow \"Service SMS\" / \"Read SMS notifications\" if listed (OTP messages are often service SMS).")
                        OutlinedButton(onClick = {
                            tryStart(
                                context,
                                Intent("miui.intent.action.APP_PERM_EDITOR").setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity").putExtra("extra_pkgname", context.packageName),
                                Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", context.packageName),
                                appDetails(context),
                            )
                        }) { Text("Other permissions") }
                    }
                    Text("${if (isXiaomi) 4 else 3}. Lock the app in Recents (long-press its card → lock), where the phone offers it, so cleaning does not close it.")
                }
            }

            item { Computers(state, prefs) }
            item { FilterSection(prefs) }

            item {
                FoldSection("Recent", if (state.recent.isEmpty()) "nothing yet" else "${state.recent.size} SMS") {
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
    }

    state.asking.firstOrNull()?.let { c ->
        var name by remember(c.address) { mutableStateOf(c.name) }
        AlertDialog(
            onDismissRequest = {},
            title = { Text("Send SMS to this computer?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${c.where} (${if (c.wifi) "Wi-Fi" else "Bluetooth"}) wants to receive every SMS this phone gets while the bridge runs. Allow only your own computer.")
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

/**
 * The test SMS before it goes: sender and text (editable, prefilled), how it will look, who gets it and the exact
 * line sent over Bluetooth. Send passes it on like a real SMS, without the filter.
 */
@Composable
private fun TestSmsDialog(state: BridgeState, onDismiss: () -> Unit) {
    var from by remember { mutableStateOf(TEST_FROM) }
    var body by remember { mutableStateOf(TEST_BODY) }
    val now = remember { System.currentTimeMillis() }
    val context = LocalContext.current
    val listening = state.clients.filter { it.subscribed && it.approved }
    val line = Protocol.smsLine(from, body, now)
    val bytes = line.toByteArray(Charsets.UTF_8)
    // The smallest MTU among the computers decides the most notifications.
    val mtu = listening.filter { !it.wifi }.minOfOrNull { it.mtu } ?: 23
    val packets = Chunker.split(bytes, Chunker.payloadSize(mtu)).size
    val code = SmsFilter.CODE.find(body)?.value
    val ok = from.isNotBlank() && body.isNotEmpty()
    // null: not sent yet; Sending: waiting for every computer to get it or fail; else the outcome.
    var outcome by remember { mutableStateOf<TestOutcome?>(null) }
    var sending by remember { mutableStateOf(false) }
    val send = {
        val service = BridgeService.instance
        if (service == null) {
            outcome = TestOutcome.Failed("The bridge is not running: Start it first.")
        } else {
            sending = true
            outcome = null
            service.submit(Sms(from.trim(), body, System.currentTimeMillis()), test = true) {
                sending = false
                outcome = it
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send a test SMS") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                outcome?.let { TestResult(it) }
                // Editable until it is sent; then the preview below shows what went.
                if (!sending && outcome == null) OutlinedTextField(
                    value = from,
                    onValueChange = { from = it.take(Protocol.MAX_FROM) },
                    label = { Text("From") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!sending && outcome == null) OutlinedTextField(
                    value = body,
                    onValueChange = { body = it.take(Protocol.MAX_BODY) },
                    label = { Text("Message") },
                    supportingText = { Text("${body.length} / ${Protocol.MAX_BODY}") },
                    minLines = 2,
                    maxLines = 5,
                    modifier = Modifier.fillMaxWidth(),
                )

                Text("Preview", style = MaterialTheme.typography.titleSmall)
                Surface(
                    shape = RoundedCornerShape(topStart = 4.dp, topEnd = 16.dp, bottomEnd = 16.dp, bottomStart = 16.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row {
                            Text(from.trim().ifEmpty { "unknown" }, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text(DateFormat.getTimeFormat(context).format(Date(now)), style = MaterialTheme.typography.bodySmall)
                        }
                        Text(body.ifEmpty { "(empty)" }, maxLines = 6, overflow = TextOverflow.Ellipsis)
                        Text(
                            if (code != null) "Code a client finds by default: $code" else "No 4–8 digit code: a client looking for one finds nothing.",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (code != null) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        )
                    }
                }

                val warn = !state.running || listening.isEmpty()
                Text(
                    when {
                        !state.running -> "The bridge is stopped: Start it first."
                        listening.isEmpty() -> "No computer is listening: the SMS waits up to 2 minutes for one to connect."
                        else -> "Goes to: " + listening.joinToString { it.name + if (it.wifi) " (Wi-Fi)" else " (Bluetooth)" }
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (warn) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    fontWeight = if (warn) FontWeight.Medium else null,
                )
                Text(
                    "The line sent (${bytes.size} bytes" +
                        (if (listening.any { !it.wifi }) ", over Bluetooth $packets notification${if (packets == 1) "" else "s"} at MTU $mtu" else "") + "):",
                    style = MaterialTheme.typography.bodySmall,
                )
                Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(6.dp), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        line.trimEnd(),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 6,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(8.dp),
                    )
                }
            }
        },
        confirmButton = {
            when {
                sending -> TextButton(onClick = {}, enabled = false) { Text("Sending…") }
                outcome is TestOutcome.Sent -> TextButton(onClick = onDismiss) { Text("Done") }
                else -> TextButton(enabled = ok && state.running, onClick = send) { Text(if (outcome == null) "Send" else "Try again") }
            }
        },
        dismissButton = {
            if (outcome !is TestOutcome.Sent) TextButton(onClick = onDismiss) { Text(if (outcome == null) "Cancel" else "Close") }
        },
    )
}

/**
 * The link at a glance, at the top of the screen: green when a computer receives the SMS, amber while one is connected
 * but not receiving yet (not approved, or not subscribed), grey while waiting for one, red when the bridge cannot work.
 */
@Composable
private fun ConnectionStatus(state: BridgeState, btOn: Boolean) {
    val c = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val green = if (dark) Color(0xFF81C784) else Color(0xFF2E7D32)
    val amber = if (dark) Color(0xFFFFB74D) else Color(0xFFB26A00)
    val receiving = state.clients.filter { it.subscribed && it.approved }
    val asking = state.clients.filter { it.subscribed && !it.approved }
    val linking = state.clients.filter { !it.subscribed }
    data class Look(val dot: Color, val title: String, val detail: String)
    val t = state.transport
    val look = when {
        !state.running -> Look(c.outline, "Not connected", "The bridge is stopped: Start it below.")
        state.problem != null && receiving.isEmpty() -> Look(c.error, "Not connected", state.problem)
        t == Transport.BLUETOOTH && !btOn -> Look(c.error, "Not connected", "Bluetooth is off.")
        t == Transport.WIFI && !state.onWifi -> Look(c.error, "Not connected", "Not on Wi-Fi: join a network, or choose Bluetooth.")
        receiving.isNotEmpty() -> Look(
            green,
            "Connected",
            "SMS go to " + receiving.joinToString { it.name + if (it.wifi) " over Wi-Fi" else " over Bluetooth" } +
                if (asking.isNotEmpty()) ". Waiting for approval: " + asking.joinToString { it.name } else "",
        )
        asking.isNotEmpty() -> Look(amber, "Waiting for approval", asking.joinToString { it.name } + " wants the SMS: allow it in the dialog or the notification.")
        linking.isNotEmpty() -> Look(amber, "Connecting…", linking.joinToString { it.name } + " is connected but has not asked for SMS yet.")
        t.wifi && state.wifiListening && state.onWifi -> Look(
            c.outline,
            "Waiting for a computer",
            "On Wi-Fi at ${state.wifiAddress ?: "this network"}" + (if (t.bluetooth && state.advertising) " and visible over Bluetooth" else "") +
                ". Pair a computer below, or connect one already paired.",
        )
        state.advertising -> Look(c.outline, "Waiting for a computer", "Visible over Bluetooth. Connect from the dashboard: Bluetooth in Connections.")
        else -> Look(c.outline, "Not connected", "Running, but not reachable yet.")
    }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = look.dot.copy(alpha = 0.12f))) {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(14.dp).background(look.dot, CircleShape))
            Column(Modifier.weight(1f)) {
                // Grey is for the dot only: the title stays readable.
                Text(look.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = if (look.dot == c.outline) c.onSurface else look.dot)
                Text(look.detail, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/**
 * Pairing over Wi-Fi: the 6-digit code to type on the computer, the check code to compare with the one the computer
 * shows, the address for computers that cannot find the phone, and the time left. Closes by itself once a computer
 * pairs (the approval dialog follows) or the 2 minutes are up.
 */
@Composable
private fun PairingDialog(state: BridgeState, p: Pairing) {
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    LaunchedEffect(p) {
        while (true) {
            now = System.currentTimeMillis()
            delay(500)
        }
    }
    val left = ((p.until - now) / 1000).coerceAtLeast(0)
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Pair a computer over Wi-Fi") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("On the computer, choose this phone and type this code:")
                Text(
                    p.code.chunked(3).joinToString(" "),
                    style = MaterialTheme.typography.displaySmall,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                )
                state.checkCode?.let {
                    Text("Check that the computer shows the check code $it for this phone. If not, cancel: another device may be pretending to be this phone.")
                }
                state.wifiAddress?.let { Text("Phone not listed? Type its address: $it", style = MaterialTheme.typography.bodySmall) }
                Text("${left / 60}:${"%02d".format(left % 60)} left", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = { BridgeService.instance?.closePairing() }) { Text("Cancel") } },
    )
}

/** What became of the test SMS: green when every computer got it, red when none did, amber otherwise. */
@Composable
private fun TestResult(o: TestOutcome) {
    val c = MaterialTheme.colorScheme
    val (title, detail, bg, fg) = when (o) {
        is TestOutcome.Sent -> Quad("Sent", "Delivered to " + o.to.joinToString() + ".", c.primaryContainer, c.onPrimaryContainer)
        is TestOutcome.Partly -> Quad(
            "Sent to some computers only",
            "Delivered to ${o.to.joinToString()}.\nNot delivered: " + o.failed.joinToString("; ") { "${it.first} (${it.second})" },
            c.tertiaryContainer, c.onTertiaryContainer,
        )
        TestOutcome.Queued -> Quad(
            "Not sent: no computer is listening",
            "It is queued and goes out if a computer connects and is approved within 2 minutes. Connect from the dashboard (Bluetooth in Connections).",
            c.tertiaryContainer, c.onTertiaryContainer,
        )
        is TestOutcome.Failed -> Quad("Could not send the test SMS", o.why, c.errorContainer, c.onErrorContainer)
    }
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(8.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

private const val TEST_FROM = "SMS Bridge"
private const val TEST_BODY = "Test code 123456"

@Composable
private fun Computers(state: BridgeState, prefs: Prefs) {
    var removed by remember { mutableIntStateOf(0) }
    // Read again when computers come, go or are named, and after Remove.
    val approved = remember(state.clients, state.asking, removed) { prefs.approved }
    val wifiPaired = remember(state.clients, state.asking, removed) { prefs.wifiComputers }
    var requirePairing by remember { mutableStateOf(prefs.requirePairing) }
    val summary = when {
        state.clients.isNotEmpty() -> "${state.clients.size} connected"
        approved.size + wifiPaired.size > 0 -> "${approved.size + wifiPaired.size} known"
        else -> "none yet"
    }
    FoldSection("Computers", summary) {
        val connected = state.clients
        if (connected.isEmpty()) Text("None connected.")
        connected.forEach { c ->
            val what = when {
                !c.subscribed -> "connected"
                c.approved -> "receiving SMS"
                else -> "waiting for approval"
            }
            Text("${c.name} · $what", fontWeight = FontWeight.Medium)
            Text(if (c.wifi) "Wi-Fi · ${c.where}" else "Bluetooth · ${c.address} · MTU ${c.mtu}", style = MaterialTheme.typography.bodySmall)
        }
        if (wifiPaired.isNotEmpty()) {
            Text("Paired over Wi-Fi", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
            wifiPaired.forEach { w ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(w.name)
                        Text(if (w.approved) "allowed" else "waiting for approval", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(onClick = {
                        BridgeService.instance?.forget("wifi:${w.id}") ?: prefs.forgetWifi(w.id)
                        removed++
                    }) { Text("Remove") }
                }
            }
        }
        if (approved.isNotEmpty()) {
            Text("Approved over Bluetooth", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))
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
        if (state.transport.bluetooth) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Require Bluetooth pairing")
                Text(
                    "Subscribing needs an encrypted, paired link. Off is better with a Mac: after Stop and Start the Mac " +
                        "asks to pair again, and the pairing is lost unless that is accepted within 30 s.",
                    style = MaterialTheme.typography.bodySmall,
                )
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
    val summary = listOfNotNull(
        filter.senders.trim().takeIf { it.isNotEmpty() }?.let { "senders: ${it.take(18)}${if (it.length > 18) "…" else ""}" },
        "codes only".takeIf { filter.codesOnly },
    ).joinToString(" · ").ifEmpty { "every SMS" }
    FoldSection("Filter", summary) {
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

/** A Section that starts folded: the title row (with [summary]) opens and closes it. Kept across rotation. */
@Composable
private fun FoldSection(title: String, summary: String? = null, content: @Composable () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = if (open) "Fold" else "Open") { open = !open },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (open) "▾" else "▸", style = MaterialTheme.typography.titleMedium, modifier = Modifier.width(22.dp))
                Text(title, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (summary != null && !open) Text(summary, style = MaterialTheme.typography.bodySmall)
            }
            if (open) content()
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
