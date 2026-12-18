package dev.doubletake.android.discovery

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import dev.doubletake.android.model.AirPlayReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class NsdAirPlayDiscovery(private val context: Context) {

    companion object {
        private const val TAG = "NsdAirPlayDiscovery"
        private const val SERVICE_AIRPLAY = "_airplay._tcp."
        private const val SERVICE_RAOP = "_raop._tcp."
        private const val PUBLISH_THROTTLE_MS = 250L
    }

    fun observeReceivers(): Flow<List<AirPlayReceiver>> = callbackFlow {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val multicastLock = wifi?.createMulticastLock("doubletake-mdns")?.apply {
            setReferenceCounted(false)
            runCatching { acquire() }.onFailure { Log.w(TAG, "acquire MulticastLock failed", it) }
        }

        val discovered = ConcurrentHashMap<String, AirPlayReceiver>()
        val nameToKey = ConcurrentHashMap<String, String>()
        val resolveQueue = Channel<Pair<NsdServiceInfo, String>>(Channel.UNLIMITED)
        val dirty = AtomicBoolean(false)
        val lastPublishAtMs = AtomicLong(0L)
        var lastPublished: List<AirPlayReceiver>? = null

        fun publishSnapshotIfNeeded() {
            if (!dirty.getAndSet(false)) return
            val list = discovered.values
                .distinctBy { it.stableKey }
                .sortedBy { it.name.lowercase() }
            if (list != lastPublished) {
                lastPublished = list
                lastPublishAtMs.set(SystemClock.elapsedRealtime())
                Log.d(TAG, "published ${list.size} NSD AirPlay receivers")
                trySend(list)
            }
        }

        fun requestPublish() {
            dirty.set(true)
        }

        val throttleJob = launch(Dispatchers.Default) {
            while (isActive) {
                if (dirty.get()) {
                    val elapsed = SystemClock.elapsedRealtime() - lastPublishAtMs.get()
                    if (lastPublished == null || elapsed >= PUBLISH_THROTTLE_MS) {
                        publishSnapshotIfNeeded()
                    }
                }
                delay(50L)
            }
        }

        // Android NsdManager on API < 34 rejects concurrent resolveService calls.
        val resolverJob = launch(Dispatchers.Default) {
            for ((info, serviceType) in resolveQueue) {
                val resolved = resolveSequentially(nsd, info) ?: continue
                val receiver = toReceiver(resolved, serviceType) ?: continue
                nameToKey[info.serviceName] = receiver.stableKey
                discovered[receiver.stableKey] = mergeReceiver(discovered[receiver.stableKey], receiver)
                requestPublish()
            }
        }

        val airplayListener = createDiscoveryListener(SERVICE_AIRPLAY, resolveQueue) { serviceName ->
            val key = nameToKey.remove(serviceName) ?: serviceName
            if (discovered.remove(key) != null) {
                requestPublish()
            }
        }
        val raopListener = createDiscoveryListener(SERVICE_RAOP, resolveQueue) { serviceName ->
            val key = nameToKey.remove(serviceName) ?: serviceName
            if (discovered.remove(key) != null) {
                requestPublish()
            }
        }

        runCatching {
            nsd.discoverServices(SERVICE_AIRPLAY, NsdManager.PROTOCOL_DNS_SD, airplayListener)
        }.onFailure { Log.e(TAG, "discover _airplay._tcp failed", it) }

        runCatching {
            nsd.discoverServices(SERVICE_RAOP, NsdManager.PROTOCOL_DNS_SD, raopListener)
        }.onFailure { Log.e(TAG, "discover _raop._tcp failed", it) }

        awaitClose {
            runCatching { nsd.stopServiceDiscovery(airplayListener) }
            runCatching { nsd.stopServiceDiscovery(raopListener) }
            resolveQueue.close()
            resolverJob.cancel()
            throttleJob.cancel()
            runCatching {
                if (multicastLock?.isHeld == true) {
                    multicastLock.release()
                }
            }
        }
    }

    private fun createDiscoveryListener(
        serviceType: String,
        resolveQueue: Channel<Pair<NsdServiceInfo, String>>,
        onLostKey: (String) -> Unit,
    ): NsdManager.DiscoveryListener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(regType: String) {
            Log.d(TAG, "NSD discovery started: $regType")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            resolveQueue.trySend(serviceInfo to serviceType)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.d(TAG, "NSD service lost: ${serviceInfo.serviceName}")
            onLostKey(serviceInfo.serviceName)
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.d(TAG, "NSD discovery stopped: $serviceType")
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e(TAG, "NSD start discovery failed ($serviceType): code=$errorCode")
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.w(TAG, "NSD stop discovery failed ($serviceType): code=$errorCode")
        }
    }

    private suspend fun resolveSequentially(nsd: NsdManager, info: NsdServiceInfo): NsdServiceInfo? {
        return kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            @Suppress("DEPRECATION")
            val listener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                    Log.w(TAG, "resolve failed for ${serviceInfo.serviceName}: code=$errorCode")
                    if (cont.isActive) cont.resumeWith(Result.success(null))
                }

                override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                    if (cont.isActive) cont.resumeWith(Result.success(serviceInfo))
                }
            }
            runCatching {
                @Suppress("DEPRECATION")
                nsd.resolveService(info, listener)
            }.onFailure { err ->
                Log.w(TAG, "resolveService threw for ${info.serviceName}: ${err.message}")
                if (cont.isActive) cont.resumeWith(Result.success(null))
            }
        }
    }

    private fun toReceiver(info: NsdServiceInfo, serviceType: String): AirPlayReceiver? {
        val addresses = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            info.hostAddresses
        } else {
            @Suppress("DEPRECATION")
            listOfNotNull(info.host)
        }
        val preferred = addresses.firstOrNull { it is Inet4Address } ?: addresses.firstOrNull() ?: return null
        val hostIp = preferred.hostAddress ?: return null
        val txt = info.attributes.mapValues { (_, bytes) ->
            bytes?.toString(Charsets.UTF_8) ?: ""
        }

        var rawName = info.serviceName
        var deviceId = txt["deviceid"] ?: ""
        if (serviceType == SERVICE_RAOP && rawName.contains("@")) {
            val parts = rawName.split("@", limit = 2)
            if (deviceId.isBlank()) deviceId = parts[0]
            rawName = parts[1]
        }

        return AirPlayReceiver(
            name = rawName,
            host = hostIp,
            port = if (info.port > 0) info.port else 7000,
            deviceId = deviceId,
            model = txt["model"] ?: "",
            rawTxt = txt,
        )
    }

    private fun mergeReceiver(existing: AirPlayReceiver?, incoming: AirPlayReceiver): AirPlayReceiver {
        if (existing == null) return incoming
        // Prefer _airplay._tcp port/TXT over RAOP when both resolve for the same device.
        return if (incoming.port != 7000 && existing.port == 7000) {
            existing.copy(rawTxt = existing.rawTxt + incoming.rawTxt)
        } else {
            incoming.copy(
                model = incoming.model.ifBlank { existing.model },
                rawTxt = existing.rawTxt + incoming.rawTxt,
            )
        }
    }
}
