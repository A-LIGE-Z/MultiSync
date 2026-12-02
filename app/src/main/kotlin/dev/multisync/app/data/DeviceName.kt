package dev.multisync.app.data

import android.content.Context
import android.os.Build
import android.provider.Settings

/** Human-friendly device name: market name first, then manufacturer/model, never a bare codename when avoidable. */
object DeviceName {
    fun display(context: Context): String {
        systemProperty("ro.product.marketname").takeIf { it.isNotBlank() }?.let { return it }
        systemProperty("ro.product.odm.marketname").takeIf { it.isNotBlank() }?.let { return it }
        runCatching {
            Settings.Global.getString(context.contentResolver, "device_name")
        }.getOrNull()?.trim()?.takeIf { it.isNotBlank() }?.let { return it }
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        return when {
            model.isBlank() -> manufacturer.ifBlank { "Android 设备" }
            manufacturer.isBlank() || model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
    }

    private fun systemProperty(key: String): String = runCatching {
        val process = ProcessBuilder("/system/bin/getprop", key).redirectErrorStream(true).start()
        val value = process.inputStream.bufferedReader().use { it.readText() }.trim()
        process.waitFor()
        value
    }.getOrDefault("")
}
