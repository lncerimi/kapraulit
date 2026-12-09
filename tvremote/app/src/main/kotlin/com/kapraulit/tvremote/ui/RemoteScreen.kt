package com.kapraulit.tvremote.ui

import android.view.KeyEvent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kapraulit.tvremote.Conn
import com.kapraulit.tvremote.PairTarget
import com.kapraulit.tvremote.RemoteController
import com.kapraulit.tvremote.data.Device
import com.kapraulit.tvremote.net.NetState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun RemoteScreen(
    controller: RemoteController,
    devices: List<Device>,
    selected: Device,
    haptics: Haptics,
    onSelect: (String) -> Unit,
    onAdd: () -> Unit,
    onLog: () -> Unit,
    onRepair: (PairTarget) -> Unit,
) {
    val conns by controller.conn.collectAsStateWithLifecycle()
    val net by controller.network.state.collectAsStateWithLifecycle()
    val conn = conns[selected.id] ?: Conn.Idle
    // The id is captured at press time, so a press always goes to the tab it was made on.
    val press: (Int) -> Unit = { code ->
        if (controller.sendKey(selected.id, code)) haptics.tick() else haptics.fail()
    }

    Column(
        Modifier.fillMaxSize().background(Bg).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DeviceTabs(devices, selected.id, conns, onSelect, onAdd, onLog, onForget = { controller.forget(selected.id) }, selectedName = selected.name)
        StatusLine(selected, conn, net, onRetry = { controller.retry(selected.id) }, onRepair = {
            onRepair(PairTarget(selected.name, selected.serviceName, selected.host, replaceId = selected.id))
        })
        Spacer(Modifier.height(12.dp))
        TextSender(enabled = conn is Conn.Connected) { text ->
            val ok = controller.sendText(selected.id, text)
            if (ok) haptics.tick() else haptics.fail()
            ok
        }
        Spacer(Modifier.height(20.dp))
        DPad(press)
        Spacer(Modifier.height(20.dp))
        KeyRow {
            RemoteKey(icon = Icons.AutoMirrored.Filled.ArrowBack, label = "Back") { press(KeyEvent.KEYCODE_BACK) }
            RemoteKey(icon = Icons.Filled.Home, label = "Home") { press(KeyEvent.KEYCODE_HOME) }
            RemoteKey(icon = Icons.Filled.Menu, label = "Menu") { press(KeyEvent.KEYCODE_MENU) }
        }
        KeyRow {
            RemoteKey(text = "VOL −", label = "Volume down") { press(KeyEvent.KEYCODE_VOLUME_DOWN) }
            RemoteKey(text = "MUTE", label = "Mute") { press(KeyEvent.KEYCODE_VOLUME_MUTE) }
            RemoteKey(text = "VOL +", label = "Volume up") { press(KeyEvent.KEYCODE_VOLUME_UP) }
        }
        KeyRow {
            RemoteKey(icon = Icons.Filled.PlayArrow, label = "Play/pause") { press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) }
            RemoteKey(text = "⏻", label = "Power", tint = Bad) { press(KeyEvent.KEYCODE_POWER) }
        }
        Text(
            "Volume keys do nothing if the sound goes out over HDMI to a receiver or soundbar that the device doesn't control.",
            color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
        )
        BurstTest(controller, selected.id, haptics)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun DeviceTabs(
    devices: List<Device>,
    selectedId: String,
    conns: Map<String, Conn>,
    onSelect: (String) -> Unit,
    onAdd: () -> Unit,
    onLog: () -> Unit,
    onForget: () -> Unit,
    selectedName: String,
) {
    var menu by remember { mutableStateOf(false) }
    var confirmForget by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).background(Panel, RoundedCornerShape(14.dp)).padding(4.dp)) {
            devices.forEach { d ->
                val active = d.id == selectedId
                Surface(
                    onClick = { onSelect(d.id) },
                    color = if (active) Accent else Color.Transparent,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.weight(1f).height(48.dp),
                ) {
                    Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Box(Modifier.size(8.dp).background(dotColor(conns[d.id]), CircleShape))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            d.name, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (active) Color.Black else Color.White,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                        )
                    }
                }
            }
        }
        IconButton(onClick = onAdd) { Icon(Icons.Filled.Add, "Add a device", tint = Color.White) }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, "More", tint = Color.White) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(text = { Text("Connection log") }, onClick = { menu = false; onLog() })
                DropdownMenuItem(text = { Text("Forget \"$selectedName\"…") }, onClick = { menu = false; confirmForget = true })
            }
        }
    }
    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Forget $selectedName?") },
            text = { Text("You'll need to pair it again with a code from the screen. Other devices stay paired.") },
            confirmButton = { TextButton(onClick = { confirmForget = false; onForget() }) { Text("Forget", color = Bad) } },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Cancel") } },
        )
    }
}

private fun dotColor(c: Conn?) = when (c) {
    is Conn.Connected -> Good
    is Conn.Connecting, null, Conn.Idle -> Warn
    else -> Bad
}

@Composable
private fun StatusLine(device: Device, conn: Conn, net: NetState, onRetry: () -> Unit, onRepair: () -> Unit) {
    val (text, color) = when {
        net == NetState.CELLULAR_ONLY -> "Not on your home network. Connect to Wi-Fi to use the remote." to Bad
        net == NetState.NONE -> "No network connection." to Bad
        else -> when (conn) {
            is Conn.Connected -> buildString {
                append("Connected")
                conn.state.currentApp?.takeIf { it.isNotBlank() }?.let { append(" · $it") }
                if (conn.state.poweredOn == false) append(" · screen off")
                conn.state.volumeLevel?.let { lvl -> append(" · vol $lvl/${conn.state.volumeMax}"); if (conn.state.muted == true) append(" (muted)") }
            } to Good
            Conn.Connecting, Conn.Idle -> "Connecting to ${device.host}…" to Warn
            Conn.NoNetwork -> "Not on your home network." to Bad
            is Conn.Unreachable -> "${conn.reason} Retrying." to Bad
            is Conn.KeyChanged -> "Security warning: ${device.name} presented a different security key than when it was paired. Not connecting." to Bad
            is Conn.NeedsPairing -> conn.reason to Bad
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp)) {
        Text(text, color = color, fontSize = 13.sp)
        when (conn) {
            is Conn.Unreachable -> TextButton(onClick = onRetry) { Text("Try now") }
            is Conn.KeyChanged -> {
                Text(
                    "This happens if the device was reset or its remote service data was cleared, or if something else on the network is pretending to be it. Re-pair only if you know which.",
                    color = Dim, fontSize = 12.sp,
                )
                Row {
                    TextButton(onClick = onRepair) { Text("Re-pair") }
                    TextButton(onClick = onRetry) { Text("Try again") }
                }
            }
            is Conn.NeedsPairing -> TextButton(onClick = onRepair) { Text("Pair again") }
            else -> {}
        }
    }
}

@Composable
private fun TextSender(enabled: Boolean, send: (String) -> Boolean) {
    var text by remember { mutableStateOf("") }
    val submit = { if (text.isNotEmpty() && send(text)) text = "" }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = { Text("Type on the TV (search, passwords…)") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { submit() }),
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(8.dp))
        Surface(onClick = { submit() }, enabled = enabled, color = if (enabled) Accent else Key, shape = RoundedCornerShape(12.dp), modifier = Modifier.height(56.dp)) {
            Box(Modifier.padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
                Text("Send", color = if (enabled) Color.Black else Dim, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun DPad(press: (Int) -> Unit) {
    Box(Modifier.size(300.dp).background(Panel, CircleShape), contentAlignment = Alignment.Center) {
        val arrow = Modifier.size(92.dp)
        DirKey(Icons.Filled.KeyboardArrowUp, "Up", arrow.align(Alignment.TopCenter)) { press(KeyEvent.KEYCODE_DPAD_UP) }
        DirKey(Icons.Filled.KeyboardArrowDown, "Down", arrow.align(Alignment.BottomCenter)) { press(KeyEvent.KEYCODE_DPAD_DOWN) }
        DirKey(Icons.Filled.KeyboardArrowLeft, "Left", arrow.align(Alignment.CenterStart)) { press(KeyEvent.KEYCODE_DPAD_LEFT) }
        DirKey(Icons.Filled.KeyboardArrowRight, "Right", arrow.align(Alignment.CenterEnd)) { press(KeyEvent.KEYCODE_DPAD_RIGHT) }
        Surface(onClick = { press(KeyEvent.KEYCODE_DPAD_CENTER) }, shape = CircleShape, color = Key, modifier = Modifier.size(112.dp)) {
            Box(contentAlignment = Alignment.Center) { Text("OK", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun DirKey(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = CircleShape, color = Color.Transparent, modifier = modifier) {
        Box(contentAlignment = Alignment.Center) { Icon(icon, label, tint = Color.White, modifier = Modifier.size(48.dp)) }
    }
}

@Composable
private fun KeyRow(content: @Composable () -> Unit) {
    Row(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) { content() }
}

@Composable
private fun RemoteKey(icon: ImageVector? = null, text: String? = null, label: String, tint: Color = Color.White, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(18.dp), color = Key, modifier = Modifier.size(width = 96.dp, height = 64.dp)) {
        Box(contentAlignment = Alignment.Center) {
            if (icon != null) Icon(icon, label, tint = tint, modifier = Modifier.size(30.dp))
            else Text(text ?: label, color = tint, fontWeight = FontWeight.Bold, fontSize = if ((text ?: "").length <= 2) 24.sp else 16.sp)
        }
    }
}

/** Acceptance test 5: fire 50 DOWN presses as fast as possible and count what was written. */
@Composable
private fun BurstTest(controller: RemoteController, deviceId: String, haptics: Haptics) {
    val scope = rememberCoroutineScope()
    var result by remember(deviceId) { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxWidth().background(Panel, RoundedCornerShape(12.dp)).padding(12.dp)) {
        Text("Test: 50 × Down", color = Color.White, fontWeight = FontWeight.Bold)
        Text(
            "Open a long list on the TV (e.g. Settings → Apps), then run. The highlight should move exactly 50 rows.",
            color = Dim, fontSize = 12.sp,
        )
        TextButton(onClick = {
            scope.launch {
                val before = controller.keysSent(deviceId)
                var accepted = 0
                repeat(50) { if (controller.sendKey(deviceId, KeyEvent.KEYCODE_DPAD_DOWN)) accepted++ }
                delay(1500)
                val written = controller.keysSent(deviceId) - before
                result = "Requested 50, accepted $accepted, written to the network $written."
                controller.log.add("burst test: requested 50, accepted $accepted, written $written")
                haptics.tick()
            }
        }) { Text("Run") }
        result?.let { Text(it, color = Good, fontSize = 13.sp) }
    }
}
