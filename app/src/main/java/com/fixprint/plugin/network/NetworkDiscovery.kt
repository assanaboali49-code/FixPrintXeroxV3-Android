package com.fixprint.plugin.network

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import com.fixprint.plugin.data.PrintProtocol
import com.fixprint.plugin.data.PrinterConfig
import com.fixprint.plugin.data.PrinterProfile
import java.nio.charset.StandardCharsets
import java.util.UUID

class NetworkDiscovery(context: Context) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val activeListeners = mutableListOf<NsdManager.DiscoveryListener>()
    private val foundByIp = linkedMapOf<String, PrinterConfig>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun discover(durationMs: Long = 6000L, onFound: (PrinterConfig) -> Unit, onFinished: () -> Unit) {
        stop()
        foundByIp.clear()
        val types = listOf("_ipp._tcp.", "_pdl-datastream._tcp.")
        for (serviceType in types) {
            val listener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(regType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onServiceLost(service: NsdServiceInfo) {}
                override fun onServiceFound(service: NsdServiceInfo) {
                    runCatching {
                        nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(info: NsdServiceInfo, code: Int) {}
                            override fun onServiceResolved(info: NsdServiceInfo) {
                                val ip = info.host?.hostAddress ?: return
                                val name = info.serviceName?.trim().orEmpty().ifEmpty { "Printer $ip" }
                                val attrs = info.attributes ?: emptyMap()
                                val rpRaw = attrs["rp"]?.let { String(it, StandardCharsets.UTF_8).trim() }.orEmpty()
                                val tyRaw = attrs["ty"]?.let { String(it, StandardCharsets.UTF_8).trim() }.orEmpty()
                                val productRaw = attrs["product"]?.let { String(it, StandardCharsets.UTF_8).trim() }.orEmpty()
                                val combinedHint = "$name $tyRaw $productRaw"
                                val profile = guessProfile(combinedHint)
                                val isIpp = serviceType.startsWith("_ipp")
                                val cleanRp = when {
                                    rpRaw.isBlank() -> "/ipp/print"
                                    rpRaw.startsWith("/") -> rpRaw
                                    else -> "/$rpRaw"
                                }

                                val existing = foundByIp[ip]
                                if (existing != null) {
                                    // Keep the richer info without adding duplicates
                                    val merged = existing.copy(
                                        name = if (tyRaw.isNotBlank() && tyRaw.length > existing.name.length) tyRaw else existing.name,
                                        ippPath = if (isIpp && rpRaw.isNotBlank()) cleanRp else existing.ippPath,
                                        profile = if (existing.profile == PrinterProfile.GENERIC) profile else existing.profile,
                                        brand = if (existing.profile == PrinterProfile.GENERIC) profile.brand else existing.brand
                                    )
                                    foundByIp[ip] = merged
                                    return
                                }

                                val config = PrinterConfig(
                                    id = "mdns_" + UUID.nameUUIDFromBytes(ip.toByteArray()).toString(),
                                    name = if (tyRaw.isNotBlank()) tyRaw else name,
                                    ip = ip,
                                    port = profile.defaultProtocol.defaultPort,
                                    protocol = profile.defaultProtocol,
                                    brand = profile.brand,
                                    profile = profile,
                                    ippPath = cleanRp
                                )
                                foundByIp[ip] = config
                                mainHandler.post { onFound(config) }
                            }
                        })
                    }
                }
            }
            activeListeners.add(listener)
            runCatching { nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener) }
        }
        mainHandler.postDelayed({
            stop()
            onFinished()
        }, durationMs)
    }

    fun getDiscovered(): List<PrinterConfig> = foundByIp.values.toList()

    fun stop() {
        for (l in activeListeners) runCatching { nsdManager.stopServiceDiscovery(l) }
        activeListeners.clear()
    }

    private fun guessProfile(hint: String): PrinterProfile {
        val n = hint.lowercase()
        return when {
            n.contains("altalink") || n.contains("c80") || n.contains("b80") || n.contains("c81") -> PrinterProfile.XEROX_ALTALINK
            n.contains("versalink") || n.contains("c405") || n.contains("b405") || n.contains("c70") || n.contains("b70") -> PrinterProfile.XEROX_VERSALINK
            n.contains("workcentre") || n.contains("wc78") || n.contains("783") || n.contains("784") || n.contains("785") || n.contains("6605") -> PrinterProfile.XEROX_WORKCENTRE_78
            n.contains("phaser") -> PrinterProfile.XEROX_PHASER
            n.contains("xerox") -> PrinterProfile.XEROX_ALTALINK
            n.contains("ricoh") || n.contains("aficio") -> PrinterProfile.RICOH
            n.contains("kyocera") || n.contains("taskalfa") || n.contains("ecosys") -> PrinterProfile.KYOCERA
            n.contains("toshiba") || n.contains("e-studio") -> PrinterProfile.TOSHIBA
            n.contains("brother") -> PrinterProfile.BROTHER
            n.contains("lexmark") -> PrinterProfile.LEXMARK
            else -> PrinterProfile.GENERIC
        }
    }
}
