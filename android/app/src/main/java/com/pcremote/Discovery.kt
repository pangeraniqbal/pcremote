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
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

object Net {
    /** Apakah alamat merujuk ke loopback lokal (mis. kabel USB via adb reverse tcp:45820 tcp:45820). */
    fun isLoopback(host: String): Boolean {
        val h = host.trim()
        return h == "127.0.0.1" || h.equals("localhost", ignoreCase = true) || h == "::1"
    }

    /** Cek apakah alamat IP berada di subnet antarmuka USB Tethering / RNDIS / Ethernet lokal. */
    fun isUsbSubnet(host: String): Boolean {
        val parts = host.trim().split('.')
        if (parts.size != 4) return false
        val b0 = parts[0].toIntOrNull() ?: return false
        val b1 = parts[1].toIntOrNull() ?: return false
        val b2 = parts[2].toIntOrNull() ?: return false
        return runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            ifaces.any { ni ->
                if (!ni.isUp || ni.isLoopback) return@any false
                val n = ni.name.lowercase()
                val isUsbIface = n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm") || n.startsWith("eth")
                if (!isUsbIface) return@any false
                ni.interfaceAddresses.any { ia ->
                    val addr = ia.address as? Inet4Address ?: return@any false
                    val b = addr.address
                    (b[0].toInt() and 0xFF) == b0 &&
                        (b[1].toInt() and 0xFF) == b1 &&
                        (b[2].toInt() and 0xFF) == b2
                }
            }
        }.getOrDefault(false)
    }

    /** Deteksi jenis jalur koneksi aktif untuk diagnostik & pemilihan profil otomatis. */
    fun detectLinkType(ctx: Context, host: String): String = when {
        isLoopback(host) -> "USB/ADB"
        isUsbSubnet(host) -> "USB LAN"
        else -> {
            // Jika USB Ethernet aktif dan tidak ada Wi-Fi aktif, tandai USB LAN
            if (usbEthernet(ctx) != null && wifi(ctx) == null) "USB LAN" else "Wi-Fi"
        }
    }

    /** Jaringan USB Tethering / Ethernet aktif bila tersedia. */
    @Suppress("DEPRECATION")
    fun usbEthernet(ctx: Context): Network? = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val active = cm.activeNetwork
        if (active != null && cm.getNetworkCapabilities(active)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true) {
            active
        } else {
            val all = cm.allNetworks.filter {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true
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

    /**
     * Pilih Network terbaik untuk mengikat socket sesuai target host:
     * - 127.0.0.1 / localhost (ADB USB): JANGAN ikat ke Wi-Fi (return null -> loopback OS).
     * - Subnet USB Tethering (rndis/usb/eth): gunakan Ethernet atau rute default OS (JANGAN ikat ke Wi-Fi).
     * - LAN Wi-Fi biasa: ikat ke Wi-Fi bila preferWifiBind aktif.
     */
    fun networkForHost(ctx: Context, host: String, preferWifiBind: Boolean): Network? = when {
        isLoopback(host) -> null
        isUsbSubnet(host) -> usbEthernet(ctx)
        preferWifiBind -> wifi(ctx)
        else -> null
    }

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
            val passes = buildList<Network?> {
                Net.usbEthernet(ctx)?.let { add(it) }
                Net.wifi(ctx)?.let { if (it !in this) add(it) }
                add(null)
            }
            val perPass = (timeoutMs / passes.size).coerceAtLeast(550L)

            for (net in passes) {
                if (!isActive) break
                try {
                    DatagramSocket().use { s ->
                        net?.let { runCatching { it.bindSocket(s) } }
                        s.broadcast = true
                        s.soTimeout = 150
                        val payload = "PCREMOTE_DISCOVER".toByteArray()
                        val targets = broadcastTargets()
                        val startAt = SystemClock.elapsedRealtime()
                        val end = startAt + perPass
                        var lastSend = 0L
                        var swept = false
                        val buf = ByteArray(512)
                        while (isActive && SystemClock.elapsedRealtime() < end) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastSend >= 350) {
                                lastSend = now
                                for (t in targets) runCatching { s.send(DatagramPacket(payload, payload.size, t, PORT)) }
                            }
                            // Fallback unicast /24: bila router memblokir UDP broadcast 255.255.255.255 setelah sleep/hibernate
                            if (!swept && now - startAt >= 320 && (found.isEmpty() || (onlyId != null && !found.containsKey(onlyId)))) {
                                swept = true
                                sweepUnicastSubnets(s, payload)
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

    /** Kirim probe 17 byte secara unicast ke seluruh host /24 di LAN privat lokal (< 5 ms). */
    private fun sweepUnicastSubnets(s: DatagramSocket, payload: ByteArray) {
        val prefixes = LinkedHashSet<Pair<ByteArray, Int>>()
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces().toList()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val addr = ia.address as? Inet4Address ?: continue
                    val b = addr.address
                    val b0 = b[0].toInt() and 0xFF
                    val b1 = b[1].toInt() and 0xFF
                    val isPrivate = (b0 == 192 && b1 == 168) || b0 == 10 || (b0 == 172 && b1 in 16..31)
                    if (!isPrivate) continue
                    val selfLast = b[3].toInt() and 0xFF
                    if (prefixes.none { it.first[0] == b[0] && it.first[1] == b[1] && it.first[2] == b[2] }) {
                        prefixes.add(byteArrayOf(b[0], b[1], b[2], 0) to selfLast)
                    }
                    if (prefixes.size >= 4) break
                }
                if (prefixes.size >= 4) break
            }
        }
        for ((base, self) in prefixes) {
            val ip = base.clone()
            for (h in 1..254) {
                if (h == self) continue
                ip[3] = h.toByte()
                runCatching {
                    s.send(DatagramPacket(payload, payload.size, InetAddress.getByAddress(ip), PORT))
                }
            }
        }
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
