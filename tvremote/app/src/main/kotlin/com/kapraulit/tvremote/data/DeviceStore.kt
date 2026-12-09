package com.kapraulit.tvremote.data

import android.content.Context
import android.util.AtomicFile
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** A paired TV or projector. */
data class Device(
    val id: String,
    val name: String,
    /** mDNS instance name, e.g. "Hako mini". Used to find the device again when its IP changes. */
    val serviceName: String?,
    /** Last address that worked, or the one typed in. */
    val host: String,
    /** SHA-256 of the device's public key, captured at pairing. */
    val pin: String,
    val pairedAt: Long,
)

/**
 * Paired devices in one JSON file in app-private storage, written atomically (AtomicFile), so a
 * crash or kill mid-write leaves the previous list intact. It is read synchronously at startup,
 * which is what lets the remote come up without waiting on anything.
 * Only a completed pairing writes a record, so a cancelled or failed pairing leaves nothing behind.
 */
class DeviceStore(context: Context) {
    private val file = AtomicFile(File(context.filesDir, "devices.json"))
    private val _devices = MutableStateFlow(load())
    val devices: StateFlow<List<Device>> = _devices

    @Synchronized
    fun add(name: String, serviceName: String?, host: String, pin: String): Device {
        val device = Device(UUID.randomUUID().toString(), name, serviceName, host, pin, System.currentTimeMillis())
        // Re-pairing the same device replaces its old record instead of adding a twin.
        val rest = _devices.value.filterNot { it.pin == pin || (serviceName != null && it.serviceName == serviceName) }
        save(rest + device)
        return device
    }

    @Synchronized
    fun update(id: String, change: (Device) -> Device) {
        save(_devices.value.map { if (it.id == id) change(it) else it })
    }

    @Synchronized
    fun remove(id: String) = save(_devices.value.filterNot { it.id == id })

    private fun save(list: List<Device>) {
        val json = JSONArray(list.map {
            JSONObject().put("id", it.id).put("name", it.name).put("serviceName", it.serviceName ?: JSONObject.NULL)
                .put("host", it.host).put("pin", it.pin).put("pairedAt", it.pairedAt)
        }).toString()
        val out = file.startWrite()
        try {
            out.write(json.toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
        _devices.value = list
    }

    private fun load(): List<Device> = runCatching {
        if (!file.baseFile.exists()) return emptyList()
        val arr = JSONArray(String(file.readFully()))
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Device(
                id = o.getString("id"),
                name = o.getString("name"),
                serviceName = if (o.isNull("serviceName")) null else o.getString("serviceName"),
                host = o.getString("host"),
                pin = o.getString("pin"),
                pairedAt = o.getLong("pairedAt"),
            )
        }
    }.getOrElse { emptyList() }
}
