package com.kapraulit.tvremote.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.kapraulit.tvremote.RemoteController

val Bg = Color(0xFF0B0B0D)
val Panel = Color(0xFF17171B)
val Key = Color(0xFF222228)
val Accent = Color(0xFF6FA8FF)
val Good = Color(0xFF5BD18B)
val Warn = Color(0xFFFFB454)
val Bad = Color(0xFFFF6B6B)
val Dim = Color(0xFF9A9AA6)

private val scheme = darkColorScheme(
    background = Bg, surface = Bg, surfaceVariant = Panel, primary = Accent,
    onBackground = Color(0xFFECECF1), onSurface = Color(0xFFECECF1),
)

enum class Screen { Remote, AddDevice, Log }

@Composable
fun App(controller: RemoteController) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("ui", Context.MODE_PRIVATE) }
    val devices by controller.store.devices.collectAsStateWithLifecycle()
    var screen by rememberSaveable { mutableStateOf(if (devices.isEmpty()) Screen.AddDevice else Screen.Remote) }
    var selectedId by rememberSaveable { mutableStateOf(prefs.getString("selected", null)) }
    val haptics = remember { Haptics(context) }

    val select: (String) -> Unit = { id ->
        selectedId = id
        prefs.edit().putString("selected", id).apply()
    }
    val selected = devices.firstOrNull { it.id == selectedId } ?: devices.firstOrNull()

    MaterialTheme(colorScheme = scheme) {
        when (screen) {
            Screen.Remote -> if (selected == null) {
                LaunchedEffect(Unit) { screen = Screen.AddDevice }
            } else {
                RemoteScreen(
                    controller = controller,
                    devices = devices,
                    selected = selected,
                    haptics = haptics,
                    onSelect = select,
                    onAdd = { screen = Screen.AddDevice },
                    onLog = { screen = Screen.Log },
                    onRepair = { target -> controller.startPairing(target); screen = Screen.AddDevice },
                )
            }
            Screen.AddDevice -> {
                BackHandler(enabled = devices.isNotEmpty()) { controller.cancelPairing(); screen = Screen.Remote }
                AddDeviceScreen(
                    controller = controller,
                    canClose = devices.isNotEmpty(),
                    onClose = { controller.cancelPairing(); screen = Screen.Remote },
                    onPaired = { id -> select(id); controller.cancelPairing(); screen = Screen.Remote },
                    onLog = { screen = Screen.Log },
                )
            }
            Screen.Log -> {
                BackHandler { screen = if (devices.isEmpty()) Screen.AddDevice else Screen.Remote }
                LogScreen(controller.log) { screen = if (devices.isEmpty()) Screen.AddDevice else Screen.Remote }
            }
        }
    }
}
