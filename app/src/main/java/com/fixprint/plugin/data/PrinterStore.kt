package com.fixprint.plugin.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class PrinterStore(context: Context) {
    private val prefs = context.getSharedPreferences("fixprint_printers", Context.MODE_PRIVATE)

    fun list(): List<PrinterConfig> {
        val raw = prefs.getString("list_json", "[]") ?: "[]"
        val arr = JSONArray(raw)
        val result = mutableListOf<PrinterConfig>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val brand = runCatching { PrinterBrand.valueOf(o.optString("brand")) }.getOrDefault(PrinterBrand.GENERIC)
            val defaultProfile = when (brand) {
                PrinterBrand.XEROX -> PrinterProfile.XEROX_ALTALINK
                PrinterBrand.RICOH -> PrinterProfile.RICOH
                PrinterBrand.KYOCERA -> PrinterProfile.KYOCERA
                PrinterBrand.TOSHIBA -> PrinterProfile.TOSHIBA
                PrinterBrand.BROTHER -> PrinterProfile.BROTHER
                PrinterBrand.LEXMARK -> PrinterProfile.LEXMARK
                PrinterBrand.GENERIC -> PrinterProfile.GENERIC
            }
            val profile = runCatching { PrinterProfile.valueOf(o.optString("profile")) }.getOrDefault(defaultProfile)
            result.add(
                PrinterConfig(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    name = o.optString("name", "Printer"),
                    ip = o.optString("ip", ""),
                    port = o.optInt("port", 9100),
                    protocol = runCatching { PrintProtocol.valueOf(o.optString("protocol")) }.getOrDefault(PrintProtocol.RAW_9100_NO_PJL),
                    brand = brand,
                    profile = profile,
                    ippPath = o.optString("ippPath", "/ipp/print"),
                    defaultTray = runCatching { PaperTray.valueOf(o.optString("defaultTray")) }.getOrDefault(PaperTray.AUTO),
                    userCode = o.optString("userCode", ""),
                    isDefault = o.optBoolean("isDefault", false)
                )
            )
        }
        return result.sortedByDescending { it.isDefault }
    }

    fun getById(id: String): PrinterConfig? = list().firstOrNull { it.id == id }
    fun getDefault(): PrinterConfig? = list().firstOrNull { it.isDefault } ?: list().firstOrNull()

    fun getLastSelectedDevice(): PrinterConfig? {
        val lastId = prefs.getString("last_device_id", null)
        if (!lastId.isNullOrBlank()) {
            getById(lastId)?.let { return it }
        }
        return getDefault()
    }

    fun setLastSelectedDevice(id: String) {
        prefs.edit().putString("last_device_id", id).apply()
    }

    fun save(config: PrinterConfig) {
        val items = list().toMutableList()
        val idx = items.indexOfFirst { it.id == config.id }
        val shouldBeDefault = config.isDefault || items.isEmpty()
        val updated = if (shouldBeDefault) items.map { it.copy(isDefault = false) }.toMutableList() else items
        val finalConfig = config.copy(isDefault = shouldBeDefault)
        if (idx >= 0) updated[idx] = finalConfig else updated.add(finalConfig)
        persistPrinters(updated)
        if (shouldBeDefault) setLastSelectedDevice(finalConfig.id)
    }

    fun setDefault(id: String) {
        persistPrinters(list().map { it.copy(isDefault = it.id == id) })
        setLastSelectedDevice(id)
    }

    fun delete(id: String) {
        val updated = list().filterNot { it.id == id }.toMutableList()
        if (updated.isNotEmpty() && updated.none { it.isDefault }) {
            updated[0] = updated[0].copy(isDefault = true)
        }
        persistPrinters(updated)
        if (prefs.getString("last_device_id", null) == id) {
            prefs.edit().putString("last_device_id", updated.firstOrNull()?.id).apply()
        }
    }

    private fun persistPrinters(items: List<PrinterConfig>) {
        val arr = JSONArray()
        for (p in items) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("ip", p.ip)
                put("port", p.port)
                put("protocol", p.protocol.name)
                put("brand", p.brand.name)
                put("profile", p.profile.name)
                put("ippPath", p.ippPath)
                put("defaultTray", p.defaultTray.name)
                put("userCode", p.userCode)
                put("isDefault", p.isDefault)
            })
        }
        prefs.edit().putString("list_json", arr.toString()).apply()
    }

    fun listPresets(): List<PrintPreset> {
        val raw = prefs.getString("presets_json", "[]") ?: "[]"
        val arr = JSONArray(raw)
        val out = mutableListOf<PrintPreset>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                PrintPreset(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    name = o.optString("name", "قالب"),
                    paperSize = runCatching { PaperSizeOption.valueOf(o.optString("paperSize")) }.getOrDefault(PaperSizeOption.A4),
                    customWidthMm = o.optDouble("customWidthMm", 320.0).toFloat(),
                    customHeightMm = o.optDouble("customHeightMm", 480.0).toFloat(),
                    pictureSize = runCatching { PictureSizeOption.valueOf(o.optString("pictureSize")) }.getOrDefault(PictureSizeOption.FIT_PAGE),
                    nUp = o.optInt("nUp", 1),
                    margin = runCatching { PageMarginOption.valueOf(o.optString("margin")) }.getOrDefault(PageMarginOption.NARROW),
                    orientation = runCatching { OrientationOption.valueOf(o.optString("orientation")) }.getOrDefault(OrientationOption.AUTO),
                    colorMode = runCatching { ColorModeOption.valueOf(o.optString("colorMode")) }.getOrDefault(ColorModeOption.COLOR),
                    duplex = runCatching { DuplexOption.valueOf(o.optString("duplex")) }.getOrDefault(DuplexOption.NONE),
                    tray = runCatching { PaperTray.valueOf(o.optString("tray")) }.getOrDefault(PaperTray.AUTO),
                    printDpi = o.optInt("printDpi", 300)
                )
            )
        }
        return out
    }

    fun savePreset(preset: PrintPreset) {
        val list = listPresets().filterNot { it.name == preset.name }.toMutableList()
        list.add(preset)
        val arr = JSONArray()
        for (p in list) {
            arr.put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("paperSize", p.paperSize.name)
                put("customWidthMm", p.customWidthMm.toDouble())
                put("customHeightMm", p.customHeightMm.toDouble())
                put("pictureSize", p.pictureSize.name)
                put("nUp", p.nUp)
                put("margin", p.margin.name)
                put("orientation", p.orientation.name)
                put("colorMode", p.colorMode.name)
                put("duplex", p.duplex.name)
                put("tray", p.tray.name)
                put("printDpi", p.printDpi)
            })
        }
        prefs.edit().putString("presets_json", arr.toString()).apply()
    }

    fun listJobs(): List<JobLogEntry> {
        val raw = prefs.getString("jobs_json", "[]") ?: "[]"
        val arr = JSONArray(raw)
        val out = mutableListOf<JobLogEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                JobLogEntry(
                    id = o.optString("id", UUID.randomUUID().toString()),
                    type = o.optString("type", "PRINT"),
                    deviceName = o.optString("deviceName", ""),
                    detail = o.optString("detail", ""),
                    success = o.optBoolean("success", true),
                    timestampMs = o.optLong("timestampMs", 0L)
                )
            )
        }
        return out.sortedByDescending { it.timestampMs }
    }

    fun addJobLog(type: String, deviceName: String, detail: String, success: Boolean) {
        val current = listJobs().toMutableList()
        current.add(
            0,
            JobLogEntry(
                id = UUID.randomUUID().toString(),
                type = type,
                deviceName = deviceName,
                detail = detail,
                success = success,
                timestampMs = System.currentTimeMillis()
            )
        )
        val trimmed = current.take(30)
        val arr = JSONArray()
        for (j in trimmed) {
            arr.put(JSONObject().apply {
                put("id", j.id)
                put("type", j.type)
                put("deviceName", j.deviceName)
                put("detail", j.detail)
                put("success", j.success)
                put("timestampMs", j.timestampMs)
            })
        }
        prefs.edit().putString("jobs_json", arr.toString()).apply()
    }

    fun clearJobLogs() {
        prefs.edit().putString("jobs_json", "[]").apply()
    }
}
