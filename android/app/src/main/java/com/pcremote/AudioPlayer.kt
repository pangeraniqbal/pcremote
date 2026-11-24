package com.pcremote

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Pemutar audio PC -> HP berlatensi sangat rendah (~30-40 ms total):
 * - Jalur utama UDP terautentikasi (PMA1, 5 ms per paket, QoS EF 0xB8) + fallback otomatis WebSocket Binary.
 * - AudioTrack PERFORMANCE_MODE_LOW_LATENCY (FastMixer Android).
 * - Adaptive Ring Jitter Buffer (target 15 ms) + koreksi clock drift halus (±0.8%) + Packet Loss Concealment (bebas klik).
 */
class PhoneAudioPlayer(private val ctx: Context) {
    companion object {
        private const val SLOTS = 32
        private const val SLOT_MASK = SLOTS - 1
        private const val TARGET_PREBUFFER = 3   // 3 paket x 5 ms = 15 ms
    }

    private val lock = Object()
    private val slotBuf = Array(SLOTS) { ByteArray(1024) }
    private val slotSeq = LongArray(SLOTS) { -1L }
    private val slotLen = IntArray(SLOTS)
    private val slotRate = IntArray(SLOTS)

    private var haveSeq = false
    private var playSeq = 0L
    private var maxSeq = 0L
    private var primed = false
    private var firstArrivalAt = 0L

    @Volatile private var running = false
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var curSid = 0
    @Volatile private var serverAddr: InetAddress? = null
    private var rxThread: Thread? = null
    private var playThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    fun start(host: String, port: Int, sid: Int, keyB64: String, onUdpReceived: () -> Unit) {
        stop()
        if (sid == 0 || keyB64.isBlank()) return
        val keyBytes = runCatching { Base64.decode(keyB64, Base64.DEFAULT) }.getOrNull() ?: return

        resetBuffer()
        curSid = sid
        running = true
        acquireWakeLock()

        val pt = Thread({ playLoop() }, "pcremote-audio-play").apply {
            isDaemon = true
            start()
        }
        val rt = Thread({ rxLoop(host, port, sid, keyBytes, onUdpReceived) }, "pcremote-audio-rx").apply {
            isDaemon = true
            start()
        }
        playThread = pt
        rxThread = rt
    }

    fun stop() {
        running = false
        curSid = 0
        val s = sock
        sock = null
        runCatching { s?.close() }
        synchronized(lock) { lock.notifyAll() }
        val rt = rxThread; rxThread = null
        val pt = playThread; playThread = null
        rt?.interrupt()
        pt?.interrupt()
        if (rt != null && rt !== Thread.currentThread()) runCatching { rt.join(150) }
        if (pt != null && pt !== Thread.currentThread()) runCatching { pt.join(150) }
        releaseWakeLock()
        resetBuffer()
    }

    /** Dipanggil bila paket audio PMA1 datang lewat fallback WebSocket Binary. */
    fun feedBinary(pkt: ByteArray) {
        if (!running || pkt.size < 20) return
        if (pkt[0] != 'P'.code.toByte() || pkt[1] != 'M'.code.toByte() ||
            pkt[2] != 'A'.code.toByte() || pkt[3] != '1'.code.toByte()
        ) return
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        val sid = bb.getInt(4)
        if (sid != curSid) return
        val seq = bb.getInt(8).toLong() and 0xFFFFFFFFL
        val sr = (bb.getShort(12).toInt() and 0xFFFF) * 100
        val len = bb.getShort(14).toInt() and 0xFFFF
        if (len in 4..1024 && 16 + len <= pkt.size) {
            enqueue(seq, sr, pkt, 16, len)
        }
    }

    private fun resetBuffer() {
        synchronized(lock) {
            for (i in 0 until SLOTS) slotSeq[i] = -1L
            haveSeq = false
            playSeq = 0L
            maxSeq = 0L
            primed = false
            firstArrivalAt = 0L
        }
    }

    private fun enqueue(seq: Long, sr: Int, data: ByteArray, offset: Int, len: Int) {
        if (sr != 48000 && sr != 44100) return
        synchronized(lock) {
            if (!haveSeq) {
                haveSeq = true
                playSeq = seq
                maxSeq = seq
                primed = false
                firstArrivalAt = SystemClock.uptimeMillis()
            } else {
                // Tangani lompatan seq (mis. restart stream di PC)
                if (seq + 100 < playSeq || seq > maxSeq + 200) {
                    for (i in 0 until SLOTS) slotSeq[i] = -1L
                    playSeq = seq
                    maxSeq = seq
                    primed = false
                    firstArrivalAt = SystemClock.uptimeMillis()
                } else {
                    if (seq < playSeq) return
                    if (seq > maxSeq) maxSeq = seq
                    if (maxSeq - playSeq > 20) {
                        playSeq = maxSeq - TARGET_PREBUFFER
                    }
                }
            }
            val idx = (seq and SLOT_MASK.toLong()).toInt()
            System.arraycopy(data, offset, slotBuf[idx], 0, len)
            slotLen[idx] = len
            slotRate[idx] = sr
            slotSeq[idx] = seq
            lock.notify()
        }
    }

    private fun sendCtrl(s: DatagramSocket, addr: InetAddress, port: Int, sid: Int, mac: Mac, cmd: Byte, ctrlBuf: ByteArray, ctrlBb: ByteBuffer) {
        ctrlBuf[0] = 'P'.code.toByte()
        ctrlBuf[1] = 'M'.code.toByte()
        ctrlBuf[2] = 'A'.code.toByte()
        ctrlBuf[3] = '1'.code.toByte()
        ctrlBb.putInt(4, sid)
        ctrlBb.putInt(8, 0)
        ctrlBuf[12] = cmd
        for (i in 13..19) ctrlBuf[i] = 0
        mac.reset()
        mac.update(ctrlBuf, 0, 20)
        val tag = mac.doFinal()
        System.arraycopy(tag, 0, ctrlBuf, 20, 8)
        runCatching { s.send(DatagramPacket(ctrlBuf, 28, addr, port)) }
    }

    private fun rxLoop(host: String, port: Int, sid: Int, keyBytes: ByteArray, onUdpReceived: () -> Unit) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        var s: DatagramSocket? = null
        var addr: InetAddress? = null
        var mac: Mac? = null
        val ctrlBuf = ByteArray(28)
        val ctrlBb = ByteBuffer.wrap(ctrlBuf).order(ByteOrder.LITTLE_ENDIAN)
        try {
            addr = InetAddress.getByName(host)
            serverAddr = addr
            mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keyBytes, "HmacSHA256")) }
            s = DatagramSocket().apply {
                Net.wifi(ctx)?.let { runCatching { it.bindSocket(this) } }
                runCatching { receiveBufferSize = 262144 }
                runCatching { trafficClass = 0xB8 }
                soTimeout = 250
            }
            sock = s

            // Registrasi awal (2 burst cepat agar langsung tembus UDP hole punching)
            sendCtrl(s, addr, port, sid, mac, 1, ctrlBuf, ctrlBb)
            var lastKeepAlive = SystemClock.uptimeMillis()
            var secondBurstSent = false
            var gotUdp = false

            val rxBuf = ByteArray(1500)
            val rxBb = ByteBuffer.wrap(rxBuf).order(ByteOrder.LITTLE_ENDIAN)
            val dp = DatagramPacket(rxBuf, rxBuf.size)

            while (running) {
                val now = SystemClock.uptimeMillis()
                if (!secondBurstSent && !gotUdp && now - lastKeepAlive >= 120) {
                    secondBurstSent = true
                    sendCtrl(s, addr, port, sid, mac, 1, ctrlBuf, ctrlBb)
                }
                if (now - lastKeepAlive >= 1800) {
                    lastKeepAlive = now
                    sendCtrl(s, addr, port, sid, mac, 1, ctrlBuf, ctrlBb)
                }

                dp.length = rxBuf.size
                try {
                    s.receive(dp)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    if (!running) break
                    continue
                }

                val n = dp.length
                if (n < 20) continue
                if (dp.address != addr) continue
                if (rxBuf[0] != 'P'.code.toByte() || rxBuf[1] != 'M'.code.toByte() ||
                    rxBuf[2] != 'A'.code.toByte() || rxBuf[3] != '1'.code.toByte()
                ) continue
                if (rxBb.getInt(4) != sid) continue

                val seq = rxBb.getInt(8).toLong() and 0xFFFFFFFFL
                val sr = (rxBb.getShort(12).toInt() and 0xFFFF) * 100
                val len = rxBb.getShort(14).toInt() and 0xFFFF
                if (len in 4..1024 && 16 + len <= n) {
                    if (!gotUdp) {
                        gotUdp = true
                        onUdpReceived()
                    }
                    enqueue(seq, sr, rxBuf, 16, len)
                }
            }
        } catch (_: Exception) {
        } finally {
            if (s != null && addr != null && mac != null && !s.isClosed) {
                sendCtrl(s, addr, port, sid, mac, 0, ctrlBuf, ctrlBb)
            }
            runCatching { s?.close() }
            if (sock === s) sock = null
        }
    }

    private fun buildTrack(sr: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val targetBuf = maxOf(minBuf, sr * 4 * 24 / 1000) // ~24 ms low-latency buffer
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(targetBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
    }

    private fun decayPcm(buf: ByteArray, len: Int, factor: Float) {
        var i = 0
        while (i + 1 < len) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val scaled = (sample * factor).toInt().coerceIn(-32768, 32767)
            buf[i] = (scaled and 0xFF).toByte()
            buf[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun playLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var track: AudioTrack? = null
        var curRate = 0
        var curAppliedRate = 0
        val outBuf = ByteArray(1024)
        var lastLen = 960
        var missCount = 0

        try {
            while (running) {
                var gotLen = 0
                var gotRate = curRate
                var ahead = 0
                var waitOnly = false

                synchronized(lock) {
                    if (!haveSeq) {
                        lock.wait(150)
                        waitOnly = true
                        return@synchronized
                    }
                    if (!primed) {
                        val ready = (maxSeq - playSeq + 1).toInt()
                        if (ready < TARGET_PREBUFFER && SystemClock.uptimeMillis() - firstArrivalAt < 18L) {
                            lock.wait(5)
                            waitOnly = true
                            return@synchronized
                        }
                        primed = true
                    }

                    ahead = (maxSeq - playSeq).toInt()
                    if (ahead > 14) {
                        // Lonjakan jitter ekstrem (> 70 ms): lompat mendekati live agar delay tidak pernah menumpuk
                        playSeq = maxSeq - TARGET_PREBUFFER
                        ahead = TARGET_PREBUFFER
                    }

                    val idx = (playSeq and SLOT_MASK.toLong()).toInt()
                    if (slotSeq[idx] != playSeq) {
                        // Tunggu sebentar (4 ms) bila paket baru saja tertukar urutannya di Wi-Fi
                        lock.wait(4)
                    }
                    ahead = (maxSeq - playSeq).toInt()
                    if (slotSeq[idx] == playSeq) {
                        gotLen = slotLen[idx]
                        gotRate = slotRate[idx]
                        System.arraycopy(slotBuf[idx], 0, outBuf, 0, gotLen)
                        slotSeq[idx] = -1L
                        playSeq++
                        ahead = (maxSeq - playSeq).toInt()
                    } else if (ahead > 0) {
                        // Satu paket hilang di Wi-Fi -> lewati seq ini & gunakan PLC halus
                        playSeq++
                    }
                }

                if (!running) break
                if (waitOnly) continue
                if (gotLen > 0) {
                    missCount = 0
                    lastLen = gotLen
                    if (track == null || curRate != gotRate) {
                        runCatching { track?.stop() }
                        runCatching { track?.release() }
                        curRate = gotRate
                        curAppliedRate = gotRate
                        track = runCatching { buildTrack(curRate).apply { play() } }.getOrNull()
                    }
                    val t = track ?: continue
                    if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        runCatching { t.play() }
                    }
                    val desiredRate = when {
                        ahead >= 7 -> (curRate * 1.008).toInt()   // +0.8%: kuras drift tanpa terdengar
                        ahead <= 0 -> (curRate * 0.996).toInt()   // -0.4%: cegah underrun tanpa jeda
                        else -> curRate
                    }
                    if (desiredRate != curAppliedRate) {
                        curAppliedRate = desiredRate
                        runCatching { t.playbackRate = desiredRate }
                    }
                    t.write(outBuf, 0, gotLen, AudioTrack.WRITE_BLOCKING)
                } else if (track != null && curRate > 0) {
                    // Packet Loss Concealment (PLC): redam lembut frame terakhir agar bebas suara pop/klik
                    missCount++
                    if (missCount <= 4) {
                        decayPcm(outBuf, lastLen, 0.55f)
                        track.write(outBuf, 0, lastLen, AudioTrack.WRITE_BLOCKING)
                    } else if (missCount == 5) {
                        outBuf.fill(0, 0, lastLen)
                        track.write(outBuf, 0, lastLen, AudioTrack.WRITE_BLOCKING)
                        runCatching { track.pause(); track.flush() }
                        synchronized(lock) {
                            if (maxSeq < playSeq) {
                                haveSeq = false
                                primed = false
                            }
                        }
                    } else {
                        synchronized(lock) {
                            if (maxSeq < playSeq) {
                                haveSeq = false
                                primed = false
                            }
                            lock.wait(30)
                        }
                    }
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            runCatching { track?.pause() }
            runCatching { track?.flush() }
            runCatching { track?.stop() }
            runCatching { track?.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pcremote:audio").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }
}
