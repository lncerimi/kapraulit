package com.kapraulit.tvremote.data

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** In-memory log (last 1500 lines) shown in the app and copyable for bug reports. Never leaves the phone. */
class EventLog {
    private val format = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines

    @Synchronized
    fun add(message: String) {
        Log.d("TvRemote", message)
        val line = "${format.format(Date())}  $message"
        val current = _lines.value
        _lines.value = if (current.size >= 1500) current.drop(300) + line else current + line
    }

    fun text(): String = _lines.value.joinToString("\n")
}
