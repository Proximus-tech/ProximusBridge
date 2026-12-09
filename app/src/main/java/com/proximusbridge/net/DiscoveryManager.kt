package com.proximusbridge.net

import com.proximusbridge.data.BridgeRepository
import com.proximusbridge.data.PeerDevice
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class DiscoveryManager(
    private val repository: BridgeRepository,
    private val httpPortProvider: () -> Int,
    private val onPeersChanged: (List<PeerDevice>) -> Unit
) {
    private val running = AtomicBoolean(false)
    private var listenSocket: DatagramSocket? = null
    private var scheduler: ScheduledExecutorService? = null
    private val discovered = ConcurrentHashMap<String, PeerDevice>()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val sched = Executors.newScheduledThreadPool(2)
        scheduler = sched

        // Listener thread
        sched.execute { listenLoop() }

        // Periodic beacon every 2.5s + prune stale peers (> 11s)
        sched.scheduleAtFixedRate({
            try {
                sendBeacon()
                pruneStalePeers()
            } catch (_: Exception) {}
        }, 200, 2500, TimeUnit.MILLISECONDS)
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { listenSocket?.close() } catch (_: Exception) {}
        listenSocket = null
        try { scheduler?.shutdownNow() } catch (_: Exception) {}
        scheduler = null
    }

    fun triggerProbe() {
        scheduler?.execute {
            try {
                sendProbe()
                sendBeacon()
            } catch (_: Exception) {}
        }
    }

    fun notifyManualListChanged() {
        emitCombinedPeers()
    }

    private fun listenLoop() {
        val sock = try {
            DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                bind(InetSocketAddress(DISCOVERY_PORT))
                soTimeout = 2000
            }
        } catch (_: Exception) {
            return
        }
        listenSocket = sock

        val buf = ByteArray(2048)
        while (running.get()) {
            try {
                val pkt = DatagramPacket(buf, buf.size)
                sock.receive(pkt)
                val msg = String(pkt.data, 0, pkt.length, StandardCharsets.UTF_8)
                val json = JSONObject(msg)
                if (json.optString("app") != "ProximusBridge") continue

                if (json.optBoolean("probe", false)) {
                    sendBeacon()
                    continue
                }

                val myId = repository.getSettings().deviceId
                val peerId = json.optString("id")
                if (peerId.isBlank() || peerId == myId) continue

                val advertisedIp = json.optString("ip").takeIf { it.isNotBlank() && it != "127.0.0.1" }
                    ?: pkt.address.hostAddress.orEmpty()
                if (advertisedIp.isBlank()) continue

                val peer = PeerDevice(
                    id = peerId,
                    name = json.optString("name", advertisedIp),
                    platform = json.optString("platform", "android"),
                    ip = advertisedIp,
                    port = json.optInt("port", DEFAULT_HTTP_PORT),
                    pinRequired = json.optBoolean("pinRequired", false),
                    isManual = false,
                    lastSeenMs = System.currentTimeMillis()
                )
                discovered[peerId] = peer
                emitCombinedPeers()
            } catch (_: Exception) {
            }
        }
    }

    private fun sendBeacon() {
        val port = httpPortProvider()
        if (port <= 0) return
        val settings = repository.getSettings()
        val ip = LanUtils.getLocalLanIp()
        val payload = JSONObject().apply {
            put("app", "ProximusBridge")
            put("v", 1)
            put("id", settings.deviceId)
            put("name", settings.deviceName)
            put("platform", repository.platformType())
            put("ip", ip)
            put("port", port)
            put("pinRequired", settings.pinCode.isNotBlank())
        }.toString().toByteArray(StandardCharsets.UTF_8)
        broadcastBytes(payload)
    }

    private fun sendProbe() {
        val payload = JSONObject().apply {
            put("app", "ProximusBridge")
            put("probe", true)
        }.toString().toByteArray(StandardCharsets.UTF_8)
        broadcastBytes(payload)
    }

    private fun broadcastBytes(payload: ByteArray) {
        try {
            DatagramSocket().use { ds ->
                ds.broadcast = true
                for (bcast in LanUtils.getBroadcastAddresses()) {
                    try {
                        val pkt = DatagramPacket(payload, payload.size, bcast, DISCOVERY_PORT)
                        ds.send(pkt)
                    } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {}
    }

    private fun pruneStalePeers() {
        val now = System.currentTimeMillis()
        var removed = false
        val iter = discovered.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (now - e.value.lastSeenMs > 12_000L) {
                iter.remove()
                removed = true
            }
        }
        if (removed) emitCombinedPeers()
    }

    private fun emitCombinedPeers() {
        val auto = discovered.values.sortedBy { it.name.lowercase() }
        val autoKeys = auto.map { "${it.ip}:${it.port}" }.toSet()
        val manual = repository.getManualPeers().filter { "${it.ip}:${it.port}" !in autoKeys }
        onPeersChanged(auto + manual)
    }

    companion object {
        const val DISCOVERY_PORT = 47555
        const val DEFAULT_HTTP_PORT = 47556
    }
}
