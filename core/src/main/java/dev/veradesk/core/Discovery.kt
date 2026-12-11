package dev.veradesk.core

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.ArrayDeque

data class DiscoveredDevice(
    val serviceName: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val deviceId: String
)

/** Advertises the controlled device on the local network via mDNS/NSD. */
class VeradeskAdvertiser(context: Context) {

    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private var listener: NsdManager.RegistrationListener? = null
    private var registered = false

    fun start(port: Int, deviceId: String, deviceName: String): Boolean {
        if (registered) return true
        val info = NsdServiceInfo().apply {
            serviceName = "Veradesk-${deviceId.take(6)}"
            serviceType = SERVICE_TYPE
            this.port = port
            setAttribute("id", deviceId)
            setAttribute("name", deviceName.take(48))
            setAttribute("v", "1")
        }
        val registration = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                registered = true
                SessionLog.log("discovery", "Advertising ${serviceInfo.serviceName} on port $port")
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                registered = false
                SessionLog.log("discovery", "Advertising failed: $errorCode")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                registered = false
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                registered = false
            }
        }
        listener = registration
        return runCatching {
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration)
            true
        }.getOrElse {
            SessionLog.log("discovery", "Unable to advertise: ${it.message}")
            false
        }
    }

    fun stop() {
        val current = listener ?: return
        listener = null
        registered = false
        runCatching { nsd.unregisterService(current) }
    }

    companion object {
        const val SERVICE_TYPE = "_veradesk._tcp."
    }
}

/** Discovers controlled devices on the local network. Callbacks arrive on the main thread. */
class VeradeskDiscovery(
    context: Context,
    private val onFound: (DiscoveredDevice) -> Unit,
    private val onLost: (String) -> Unit,
    private val onError: (String) -> Unit = {}
) {

    private val nsd = context.applicationContext.getSystemService(NsdManager::class.java)
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var started = false

    private val discoveryListener = object : NsdManager.DiscoveryListener {
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            started = false
            onError("Discovery failed: $errorCode")
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            onError("Discovery stop failed: $errorCode")
        }

        override fun onDiscoveryStarted(serviceType: String) {
            started = true
            SessionLog.log("discovery", "Searching for Veradesk devices")
        }

        override fun onDiscoveryStopped(serviceType: String) {
            started = false
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            if (serviceInfo.serviceType != VeradeskAdvertiser.SERVICE_TYPE) return
            synchronized(queue) {
                queue.addLast(serviceInfo)
                if (!resolving) resolveNext()
            }
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            onLost(serviceInfo.serviceName)
        }
    }

    private fun resolveNext() {
        val next = synchronized(queue) {
            if (resolving) return
            val item = queue.pollFirst()
            if (item != null) resolving = true
            item
        } ?: return

        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                SessionLog.log("discovery", "Resolve failed: $errorCode")
                finishResolve()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val host = serviceInfo.host?.hostAddress
                if (host != null) {
                    val attributes = serviceInfo.attributes
                    val id = attributes["id"]?.toString(Charsets.UTF_8) ?: ""
                    val name = attributes["name"]?.toString(Charsets.UTF_8)
                        ?: serviceInfo.serviceName.removePrefix("Veradesk-")
                    onFound(
                        DiscoveredDevice(
                            serviceName = serviceInfo.serviceName,
                            displayName = name,
                            host = host,
                            port = serviceInfo.port,
                            deviceId = id
                        )
                    )
                }
                finishResolve()
            }
        })
    }

    private fun finishResolve() {
        synchronized(queue) { resolving = false }
        resolveNext()
    }

    fun start() {
        if (started) return
        runCatching {
            nsd.discoverServices(
                VeradeskAdvertiser.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                discoveryListener
            )
        }.onFailure { onError("Unable to start discovery: ${it.message}") }
    }

    fun stop() {
        started = false
        runCatching { nsd.stopServiceDiscovery(discoveryListener) }
    }
}
