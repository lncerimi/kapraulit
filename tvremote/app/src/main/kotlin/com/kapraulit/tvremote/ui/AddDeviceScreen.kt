package com.kapraulit.tvremote.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kapraulit.tvremote.PairTarget
import com.kapraulit.tvremote.Pairing
import com.kapraulit.tvremote.RemoteController
import com.kapraulit.tvremote.net.NetState

@Composable
fun AddDeviceScreen(
    controller: RemoteController,
    canClose: Boolean,
    onClose: () -> Unit,
    onPaired: (String) -> Unit,
    onLog: () -> Unit,
) {
    val pairing by controller.pairing.collectAsStateWithLifecycle()
    val found by controller.discovery.found.collectAsStateWithLifecycle()
    val status by controller.discovery.status.collectAsStateWithLifecycle()
    val net by controller.network.state.collectAsStateWithLifecycle()
    val paired by controller.store.devices.collectAsStateWithLifecycle()
    val scanning by controller.discovery.scanning.collectAsStateWithLifecycle()

    LaunchedEffect(pairing) { (pairing as? Pairing.Done)?.let { onPaired(it.deviceId) } }
    LaunchedEffect(Unit) { controller.discovery.start() }

    Column(
        Modifier.fillMaxSize().background(Bg).safeDrawingPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Add a TV or projector", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.weight(1f))
            TextButton(onClick = onLog) { Text("Log") }
            if (canClose) TextButton(onClick = onClose) { Text("Close") }
        }

        when (val p = pairing) {
            is Pairing.Idle, is Pairing.Done -> {
                if (net != NetState.LOCAL) {
                    Text("The phone isn't on Wi-Fi. Join the same network as the TV first.", color = Bad)
                }
                PermissionCard()
                Text("Found on this network", color = Dim, fontSize = 13.sp)
                Text(status, color = Dim, fontSize = 12.sp)
                if (found.isEmpty()) {
                    Text(
                        "Nothing yet. Make sure the device is on and awake. If nothing appears after the network scan, the phone may be on a guest network or one that keeps devices apart; add it by IP below.",
                        color = Dim, fontSize = 13.sp,
                    )
                }
                found.values.sortedBy { it.displayName }.forEach { d ->
                    val existing = paired.firstOrNull { (d.serviceName != null && it.serviceName == d.serviceName) || it.host == d.host }
                    Surface(
                        onClick = { controller.startPairing(PairTarget(d.serviceName ?: "TV at ${d.host}", d.serviceName, d.host, replaceId = existing?.id)) },
                        color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            Text(d.displayName, color = Color.White, fontWeight = FontWeight.Bold)
                            Text("${d.host}:${d.port}" + if (existing != null) " · already paired (tap to pair again)" else "", color = Dim, fontSize = 12.sp)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { controller.discovery.start(); controller.discovery.scan() }, enabled = !scanning) {
                        Text(if (scanning) "Scanning the network…" else "Scan the network again")
                    }
                    if (scanning) CircularProgressIndicator(Modifier.padding(start = 4.dp).height(18.dp))
                }
                ManualEntry { name, host -> controller.startPairing(PairTarget(name, null, host)) }
            }
            is Pairing.Connecting -> Busy("Connecting to ${p.target.host}…")
            is Pairing.AwaitingCode -> CodeEntry(p.target, p.error, onSubmit = controller::submitCode, onCancel = controller::cancelPairing)
            is Pairing.Verifying -> Busy("Checking the code…")
            is Pairing.Failed -> {
                Text("Pairing with ${p.target.name} didn't work", color = Bad, fontWeight = FontWeight.Bold)
                Text(p.message, color = Color.White)
                Row {
                    Button(onClick = { controller.startPairing(p.target) }) { Text("Try again") }
                    TextButton(onClick = controller::cancelPairing) { Text("Back") }
                }
            }
        }
    }
}

@Composable
private fun Busy(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        CircularProgressIndicator(Modifier.padding(end = 12.dp))
        Text(text, color = Color.White)
    }
}

@Composable
private fun CodeEntry(target: PairTarget, error: String?, onSubmit: (String) -> Unit, onCancel: () -> Unit) {
    var code by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(error) { if (error != null) code = "" }
    Text("Enter the code shown on ${target.name}", color = Color.White, fontSize = 18.sp)
    Text("6 characters, digits and letters A–F.", color = Dim, fontSize = 13.sp)
    OutlinedTextField(
        value = code,
        onValueChange = { v -> code = v.uppercase().filter { it in '0'..'9' || it in 'A'..'F' }.take(6) },
        singleLine = true,
        textStyle = androidx.compose.ui.text.TextStyle(fontFamily = FontFamily.Monospace, fontSize = 28.sp, color = Color.White),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onDone = { if (code.length == 6) onSubmit(code) }),
        isError = error != null,
        supportingText = { error?.let { Text(it, color = Bad) } },
        modifier = Modifier.fillMaxWidth(),
    )
    Row {
        Button(onClick = { onSubmit(code) }, enabled = code.length == 6) { Text("Pair") }
        TextButton(onClick = onCancel) { Text("Cancel") }
    }
}

@Composable
private fun ManualEntry(onPair: (name: String, host: String) -> Unit) {
    var host by rememberSaveable { mutableStateOf("") }
    var name by rememberSaveable { mutableStateOf("") }
    Spacer(Modifier.height(8.dp))
    Text("Add by IP address", color = Dim, fontSize = 13.sp)
    OutlinedTextField(
        value = host, onValueChange = { host = it.trim() }, singleLine = true,
        label = { Text("IP address, e.g. 192.168.1.127") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = name, onValueChange = { name = it }, singleLine = true,
        label = { Text("Name, e.g. Projector") },
        modifier = Modifier.fillMaxWidth(),
    )
    Button(onClick = { onPair(name.ifBlank { host }, host) }, enabled = host.isNotBlank()) { Text("Pair") }
}

/** Asks for the nearby-devices permission with a plain explanation. Discovery runs either way. */
@Composable
private fun PermissionCard() {
    val context = LocalContext.current
    val wanted = remember { wantedPermissions(context) }
    var missing by remember { mutableStateOf(wanted.filter { !granted(context, it) }) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        missing = wanted.filter { p -> !granted(context, p) }
    }
    if (missing.isEmpty()) return
    Surface(color = Panel, shape = RoundedCornerShape(12.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            Text("Let the app look for devices on your Wi-Fi", color = Color.White, fontWeight = FontWeight.Bold)
            Text(
                "Android asks before an app can find devices on your local network. It's only used to find your TV and projector, and nothing leaves your home network. If you say no, you can still add devices by IP address.",
                color = Dim, fontSize = 13.sp,
            )
            TextButton(onClick = { launcher.launch(missing.toTypedArray()) }) { Text("Allow") }
        }
    }
}

private fun granted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

private fun wantedPermissions(context: Context): List<String> = buildList {
    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.NEARBY_WIFI_DEVICES)
    // Only exists on newer Android versions; ask for it only where the platform defines it.
    val local = "android.permission.ACCESS_LOCAL_NETWORK"
    if (runCatching { context.packageManager.getPermissionInfo(local, 0) }.isSuccess) add(local)
}
