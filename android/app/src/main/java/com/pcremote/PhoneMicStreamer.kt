package com.pcremote

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import androidx.core.content.ContextCompat
import io.github.jaredmdobson.concentus.OpusApplication
import io.github.jaredmdobson.concentus.OpusEncoder
import kotlinx.coroutines.flow.MutableStateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Mesin Wireless Pro Mic Android -> Windows (v26.2):
 * - AudioRecord VOICE_COMMUNICATION 48 kHz Mono + Hardware AEC / NoiseSuppressor / AGC.
 * - DSP ringan zero-alloc: Gain (0.5x-2.5x) + Soft Limiter + Smooth Noise Gate (attack 2 ms, hold 180 ms) + Live VU.
 * - Codec Opus VOIP 48 kbps 20 ms (960 sample) + RED 2x piggyback anti-dropout Wi-Fi.
 * - Jalur utama: UDP terautentikasi PMM1 (QoS EF 0xB8); cadangan otomatis WebSocket mic.opus untuk USB ADB.
 */
class PhoneMicStreamer(private val ctx: Context) {
    companion object {
        private const val SAMPLE_RATE = 48000
        private const val FRAME_SAMPLES = 960 // 20.0 ms @ 48 kHz mono
    }

    val level = MutableStateFlow(0f)

    @Volatile var gain: Float = 1.0f
    @Volatile var noiseGateEnabled: Boolean = true
    @Volatile var muted: Boolean = false

    private val gen = AtomicInteger(0)
    @Volatile private var running = false
    private var worker: Thread? = null

    fun isRunning(): Boolean = running

    @Synchronized
    fun start(
        host: String,
        port: Int,
        udpSid: Int,
        udpKeyB64: String,
        preferWifiBind: Boolean,
        onWsFallback: (seq: Int, dataB64: String, muted: Boolean) -> Unit,
        onMode: (String) -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        stop()
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            onError("Microphone permission is required")
            return false
        }
        val myGen = gen.incrementAndGet()
        running = true
        val th = Thread({
            captureLoop(myGen, host, port, udpSid, udpKeyB64, preferWifiBind, onWsFallback, onMode, onError)
        }, "alldeck-mic-tx").apply {
            isDaemon = true
            start()
        }
        worker = th
        return true
    }

    @Synchronized
    fun stop() {
        gen.incrementAndGet()
        running = false
        val t = worker
        worker = null
        t?.interrupt()
        if (t != null && t !== Thread.currentThread()) runCatching { t.join(250) }
        level.value = 0f
    }

    private fun openAudioRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(FRAME_SAMPLES * 2)
        val bufBytes = maxOf(minBuf * 2, FRAME_SAMPLES * 2 * 4)

        val sources = intArrayOf(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
        )
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(
                    src,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufBytes,
                )
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) return rec
            runCatching { rec?.release() }
        }
        return null
    }

    private fun captureLoop(
        myGen: Int,
        host: String,
        port: Int,
        udpSid: Int,
        udpKeyB64: String,
        preferWifiBind: Boolean,
        onWsFallback: (seq: Int, dataB64: String, muted: Boolean) -> Unit,
        onMode: (String) -> Unit,
        onError: (String) -> Unit,
    ) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }

        val rec = openAudioRecord()
        if (rec == null) {
            running = false
            onError("Unable to access phone microphone")
            return
        }

        val sid = rec.audioSessionId
        val aec = runCatching { if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(sid)?.apply { enabled = true } else null }.getOrNull()
        val ns = runCatching { if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(sid)?.apply { enabled = true } else null }.getOrNull()
        val agc = runCatching { if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(sid)?.apply { enabled = true } else null }.getOrNull()

        val encoder = runCatching {
            OpusEncoder(SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                setBitrate(48000)
                setComplexity(3)
            }
        }.getOrNull()
        if (encoder == null) {
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { agc?.release() }
            runCatching { rec.release() }
            running = false
            onError("Failed to initialize Opus voice encoder")
            return
        }

        // Siapkan UDP fast-path (kecuali USB ADB loopback 127.0.0.1 yang memakai WebSocket fallback langsung)
        val keyBytes = runCatching { Base64.decode(udpKeyB64, Base64.DEFAULT) }.getOrNull()
        val canUdp = !Net.isLoopback(host) && udpSid != 0 && keyBytes != null && keyBytes.size == 16
        var udpSock: DatagramSocket? = null
        var udpAddr: InetAddress? = null
        var mac: Mac? = null
        if (canUdp) {
            runCatching {
                udpAddr = InetAddress.getByName(host)
                val s = DatagramSocket()
                Net.networkForHost(ctx, host, preferWifiBind)?.let { net ->
                    runCatching { net.bindSocket(s) }
                }
                runCatching { s.trafficClass = 0xB8 } // QoS EF low-latency voice
                s.soTimeout = 200
                udpSock = s
                mac = Mac.getInstance("HmacSHA256").apply {
                    init(SecretKeySpec(keyBytes, "HmacSHA256"))
                }
            }.onFailure {
                runCatching { udpSock?.close() }
                udpSock = null
            }
        }

        var useUdp = udpSock != null && udpAddr != null && mac != null
        onMode(if (useUdp) "udp" else "ws")

        val pcm = ShortArray(FRAME_SAMPLES)
        val opusOut = ByteArray(512)
        val prevOpus = ByteArray(512)
        var prevOpusLen = 0
        var prevOpusTick = 0L
        val udpBuf = ByteArray(1100)
        val hdrBb = ByteBuffer.wrap(udpBuf).order(ByteOrder.LITTLE_ENDIAN)

        var seq = 0
        var gateOpen = false
        var gateHoldFrames = 0
        var gateEnv = 0f
        var smoothVu = 0f
        var silentCount = 0
        var udpErrs = 0

        try {
            rec.startRecording()
            while (running && gen.get() == myGen) {
                var offset = 0
                while (offset < FRAME_SAMPLES && running && gen.get() == myGen) {
                    val r = rec.read(pcm, offset, FRAME_SAMPLES - offset)
                    if (r > 0) offset += r
                    else break
                }
                if (!running || gen.get() != myGen || offset < FRAME_SAMPLES) break

                val isMuted = muted
                val curGain = gain.coerceIn(0.5f, 2.5f)
                val useGate = noiseGateEnabled

                if (isMuted) {
                    smoothVu *= 0.6f
                    if (smoothVu < 0.005f) smoothVu = 0f
                    level.value = smoothVu
                    gateOpen = false
                    gateHoldFrames = 0
                    gateEnv = 0f
                    prevOpusLen = 0
                    seq++
                    silentCount++
                    if (silentCount == 1 || (silentCount % 5) == 0) {
                        sendPacket(
                            useUdp, udpSock, udpAddr, port, mac, udpSid, seq,
                            opusOut, 0, prevOpus, 0, true, udpBuf, hdrBb, onWsFallback,
                        )
                    }
                    continue
                }

                // 1. Hitung RMS & terapkan Gain + Soft Limiter
                var sumSq = 0.0
                for (i in 0 until FRAME_SAMPLES) {
                    var s = (pcm[i] / 32768f) * curGain
                    if (s > 0.92f || s < -0.92f) s = tanh(s.toDouble()).toFloat()
                    sumSq += (s * s).toDouble()
                    pcm[i] = (s * 32767f).toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                val rms = sqrt(sumSq / FRAME_SAMPLES).toFloat()

                // 2. Smooth Noise Gate dengan histeresis + hold 180 ms (tidak memotong akhir kata!)
                val targetGate = if (!useGate) {
                    1f
                } else {
                    if (rms >= 0.011f) {
                        gateOpen = true
                        gateHoldFrames = 9 // 180 ms
                    } else if (gateOpen) {
                        if (rms >= 0.0065f) {
                            gateHoldFrames = 6
                        } else if (gateHoldFrames > 0) {
                            gateHoldFrames--
                        } else {
                            gateOpen = false
                        }
                    }
                    if (gateOpen) 1f else 0f
                }

                if (useGate && (gateEnv > 0.001f || targetGate > 0.5f)) {
                    val step = (targetGate - gateEnv) / 96f
                    var g = gateEnv
                    for (i in 0 until FRAME_SAMPLES) {
                        if (i < 96) g = (g + step).coerceIn(0f, 1f)
                        else g = targetGate
                        if (g < 0.999f) {
                            pcm[i] = (pcm[i] * g).toInt().toShort()
                        }
                    }
                    gateEnv = targetGate
                } else if (useGate && targetGate == 0f) {
                    gateEnv = 0f
                }

                // 3. Perbarui VU meter halus (skala logaritmik ramah mata)
                val visLevel = if (useGate && gateEnv <= 0.01f) 0f else (rms * 3.8f).coerceIn(0f, 1f)
                smoothVu = if (visLevel > smoothVu) smoothVu * 0.45f + visLevel * 0.55f
                else smoothVu * 0.80f + visLevel * 0.20f
                level.value = if (smoothVu < 0.01f) 0f else smoothVu

                seq++
                // Jika Noise Gate tertutup penuh, hemat Wi-Fi (kirim keepalive muted ringan tiap 100 ms)
                if (useGate && gateEnv <= 0.001f) {
                    prevOpusLen = 0
                    silentCount++
                    if (silentCount == 1 || (silentCount % 5) == 0) {
                        sendPacket(
                            useUdp, udpSock, udpAddr, port, mac, udpSid, seq,
                            opusOut, 0, prevOpus, 0, true, udpBuf, hdrBb, onWsFallback,
                        )
                    }
                    continue
                }
                silentCount = 0

                val encLen = runCatching {
                    encoder.encode(pcm, 0, FRAME_SAMPLES, opusOut, 0, opusOut.size)
                }.getOrDefault(-1)
                if (encLen <= 0 || encLen > 512) continue

                val now = SystemClock.elapsedRealtime()
                val attachRed = useUdp && prevOpusLen > 0 && (now - prevOpusTick) < 80L && (encLen + prevOpusLen) <= 1024
                val ok = sendPacket(
                    useUdp, udpSock, udpAddr, port, mac, udpSid, seq,
                    opusOut, encLen, prevOpus, if (attachRed) prevOpusLen else 0,
                    false, udpBuf, hdrBb, onWsFallback,
                )
                if (!ok && useUdp) {
                    udpErrs++
                    if (udpErrs >= 5) {
                        useUdp = false
                        onMode("ws")
                    }
                } else {
                    udpErrs = 0
                }

                System.arraycopy(opusOut, 0, prevOpus, 0, encLen)
                prevOpusLen = encLen
                prevOpusTick = now
            }
        } catch (_: Throwable) {
        } finally {
            level.value = 0f
            runCatching { udpSock?.close() }
            runCatching { rec.stop() }
            runCatching { aec?.release() }
            runCatching { ns?.release() }
            runCatching { agc?.release() }
            runCatching { rec.release() }
            if (gen.get() == myGen) running = false
        }
    }

    private fun sendPacket(
        useUdp: Boolean,
        sock: DatagramSocket?,
        addr: InetAddress?,
        port: Int,
        mac: Mac?,
        udpSid: Int,
        seq: Int,
        opus: ByteArray,
        opusLen: Int,
        red: ByteArray,
        redLen: Int,
        muted: Boolean,
        udpBuf: ByteArray,
        hdrBb: ByteBuffer,
        onWsFallback: (seq: Int, dataB64: String, muted: Boolean) -> Unit,
    ): Boolean {
        if (useUdp && sock != null && addr != null && mac != null) {
            return runCatching {
                udpBuf[0] = 'P'.code.toByte()
                udpBuf[1] = 'M'.code.toByte()
                udpBuf[2] = 'M'.code.toByte()
                udpBuf[3] = '1'.code.toByte()
                hdrBb.putInt(4, udpSid)
                hdrBb.putInt(8, seq)
                hdrBb.putShort(12, FRAME_SAMPLES.toShort())
                hdrBb.putShort(14, opusLen.toShort())
                hdrBb.putShort(16, redLen.toShort())
                udpBuf[18] = if (muted) 1 else 0
                udpBuf[19] = 0
                if (opusLen > 0) System.arraycopy(opus, 0, udpBuf, 20, opusLen)
                if (redLen > 0) System.arraycopy(red, 0, udpBuf, 20 + opusLen, redLen)
                val bodyLen = 20 + opusLen + redLen
                mac.reset()
                mac.update(udpBuf, 0, bodyLen)
                val digest = mac.doFinal()
                System.arraycopy(digest, 0, udpBuf, bodyLen, 8)
                sock.send(DatagramPacket(udpBuf, bodyLen + 8, addr, port))
                true
            }.getOrDefault(false)
        }
        val b64 = if (muted || opusLen <= 0) "" else Base64.encodeToString(opus, 0, opusLen, Base64.NO_WRAP)
        onWsFallback(seq, b64, muted)
        return true
    }
}
