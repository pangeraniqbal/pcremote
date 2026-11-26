package com.pcremote

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

object Net {
    /**
     * Jaringan Wi-Fi aktif. Memprioritaskan activeNetwork agar tidak mengikat ke jaringan Wi-Fi lama/suspended.
     */
    @Suppress("DEPRECATION")
    fun wifi(ctx: Context): Network? = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
            active
        } else {
            val all = cm.allNetworks.filter {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                all.firstOrNull {
                    cm.getNetworkCapabilities(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED) == true
                } ?: all.firstOrNull()
            } else {
                all.firstOrNull()
            }
        }
    } catch (e: Exception) {
        null
    }
}

/** Mencari PC lewat UDP broadcast ke port 45820. Bila gagal (VPN/AP isolation), pakai IP manual. */
object Discovery {
    const val PORT = 45820

    suspend fun scan(ctx: Context, timeoutMs: Long = 1800, onlyId: String? = null): List<Found> =
        withContext(Dispatchers.IO) {
            val found = LinkedHashMap<String, Found>()
            val wifiNet = Net.wifi(ctx)
            val passes = if (wifiNet != null) listOf(wifiNet, null) else listOf(null)
            val perPass = (timeoutMs / passes.size).coerceAtLeast(600L)

            for (net in passes) {
                if (!isActive) break
                try {
                    DatagramSocket().use { s ->
                        net?.let { runCatching { it.bindSocket(s) } }
                        s.broadcast = true
                        s.soTimeout = 200
                        val payload = "PCREMOTE_DISCOVER".toByteArray()
                        val targets = broadcastTargets()
                        val end = SystemClock.elapsedRealtime() + perPass
                        var lastSend = 0L
                        val buf = ByteArray(512)
                        while (isActive && SystemClock.elapsedRealtime() < end) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastSend >= 400) {
                                lastSend = now
                                for (t in targets) runCatching { s.send(DatagramPacket(payload, payload.size, t, PORT)) }
                            }
                            try {
                                val p = DatagramPacket(buf, buf.size)
                                s.receive(p)
                                val o = JSONObject(String(p.data, 0, p.length))
                                val id = o.optString("id")
                                val host = p.address?.hostAddress
                                if (id.isEmpty() || host == null) continue
                                found[id] = Found(id, o.optString("name", "PC"), host, o.optInt("port", PORT))
                                if (onlyId != null && id == onlyId) return@withContext found.values.toList()
                            } catch (e: SocketTimeoutException) {
                                // lanjut menunggu
                            } catch (e: Exception) {
                                // paket tidak valid: abaikan
                            }
                        }
                    }
                } catch (e: Exception) {
                    // lanjut ke jalur jaringan default
                }
                if (found.isNotEmpty() && (onlyId == null || found.containsKey(onlyId))) break
            }
            found.values.toList()
        }

    private fun broadcastTargets(): List<InetAddress> {
        val l = LinkedHashSet<InetAddress>()
        runCatching { l.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) ia.broadcast?.let { l.add(it) }
            }
        }
        return l.toList()
    }
}
