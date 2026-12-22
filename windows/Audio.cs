using System.Buffers.Binary;
using System.Diagnostics;
using System.Runtime.InteropServices;
using Concentus.Enums;
using Concentus.Structs;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using NAudio.Wave;

namespace PCRemote;

record AudioSnap(int Vol, bool Muted, string Mic);
record MixerItem(int Pid, string Name, int Vol, bool Muted, string Dev, string DevId);
record AudioOutputDevice(string Id, string Name, bool IsDefault);

/// <summary>
/// Volume master, mute mic semua perangkat, ganti output default (Earphone &lt;-&gt; Bluetooth),
/// dan mixer per-aplikasi (+ Suara Sistem) di SEMUA perangkat output aktif (WASAPI).
/// Objek COM dibuat per-panggilan supaya aman dipakai dari thread mana pun.
/// </summary>
static class AudioController
{
    public const string SystemSoundsName = "Suara Sistem";
    static readonly object Gate = new();
    static readonly Dictionary<int, (string Raw, string Friendly)> Names = new();

    static MMDevice? Render(MMDeviceEnumerator en)
    {
        try { return en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia); }
        catch { return null; }
    }

    public static AudioSnap Snapshot()
    {
        lock (Gate)
        {
            int vol = 0; bool muted = false;
            try
            {
                using var en = new MMDeviceEnumerator();
                using var d = Render(en);
                if (d != null)
                {
                    var v = d.AudioEndpointVolume;
                    vol = (int)Math.Round(v.MasterVolumeLevelScalar * 100);
                    muted = v.Mute;
                }
            }
            catch { }
            return new AudioSnap(vol, muted, MicState());
        }
    }

    public static void SetVolume(int v)
    {
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                using var d = Render(en);
                if (d == null) return;
                v = Math.Clamp(v, 0, 100);
                d.AudioEndpointVolume.MasterVolumeLevelScalar = v / 100f;
                if (v > 0 && d.AudioEndpointVolume.Mute) d.AudioEndpointVolume.Mute = false;
            }
            catch { }
        }
    }

    public static void Step(int delta)
    {
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                using var d = Render(en);
                if (d == null) return;
                int cur = (int)Math.Round(d.AudioEndpointVolume.MasterVolumeLevelScalar * 100);
                int v = Math.Clamp(cur + delta, 0, 100);
                d.AudioEndpointVolume.MasterVolumeLevelScalar = v / 100f;
                if (v > 0 && d.AudioEndpointVolume.Mute) d.AudioEndpointVolume.Mute = false;
            }
            catch { }
        }
    }

    public static void ToggleMute()
    {
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                using var d = Render(en);
                if (d != null) d.AudioEndpointVolume.Mute = !d.AudioEndpointVolume.Mute;
            }
            catch { }
        }
    }

    // ---- Mikrofon: mute/unmute SEMUA perangkat rekam (berlaku untuk semua aplikasi) ----
    static string MicState()
    {
        try
        {
            using var en = new MMDeviceEnumerator();
            var devs = en.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active);
            if (devs.Count == 0) return "none";
            bool anyOn = false;
            foreach (var d in devs)
            {
                try { if (!d.AudioEndpointVolume.Mute) anyOn = true; }
                catch { }
                finally { d.Dispose(); }
            }
            return anyOn ? "on" : "off";
        }
        catch { return "none"; }
    }

    /// <returns>false bila tidak ada mikrofon aktif.</returns>
    public static bool ToggleMic()
    {
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                var devs = en.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active);
                if (devs.Count == 0) return false;
                var list = new List<MMDevice>();
                foreach (var d in devs) list.Add(d);
                bool anyOn = list.Any(d => { try { return !d.AudioEndpointVolume.Mute; } catch { return false; } });
                foreach (var d in list)
                {
                    try { d.AudioEndpointVolume.Mute = anyOn; } catch { }
                    d.Dispose();
                }
                return true;
            }
            catch { return false; }
        }
    }

    // ---- Mixer per-aplikasi & daftar/ganti perangkat output audio ----
    static string ProcName(int pid)
    {
        if (pid <= 0) return SystemSoundsName;
        string raw = "";
        Process? proc = null;
        try
        {
            proc = Process.GetProcessById(pid);
            raw = proc.ProcessName ?? "";
        }
        catch
        {
            Names.Remove(pid);
            return "PID " + pid;
        }

        try
        {
            if (Names.TryGetValue(pid, out var cached) &&
                string.Equals(cached.Raw, raw, StringComparison.OrdinalIgnoreCase))
            {
                return cached.Friendly;
            }
            string friendly = raw;
            try
            {
                var desc = proc.MainModule?.FileVersionInfo.FileDescription;
                if (!string.IsNullOrWhiteSpace(desc)) friendly = desc.Trim();
            }
            catch { }
            if (Names.Count > 300) Names.Clear();
            Names[pid] = (raw, friendly);
            return friendly;
        }
        finally
        {
            proc.Dispose();
        }
    }

    public static List<AudioOutputDevice> ListOutputs()
    {
        var res = new List<AudioOutputDevice>();
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                string defId = "";
                try
                {
                    using var def = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    defId = def.ID ?? "";
                }
                catch { }

                var devs = en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
                foreach (var d in devs)
                {
                    try
                    {
                        string id = d.ID ?? "";
                        string name = d.FriendlyName ?? "";
                        if (id.Length > 0 && name.Length > 0)
                            res.Add(new AudioOutputDevice(id, name, string.Equals(id, defId, StringComparison.OrdinalIgnoreCase)));
                    }
                    catch { }
                    finally { d.Dispose(); }
                }
            }
            catch { }
        }
        return res;
    }

    /// <summary>Ganti perangkat output audio default Windows (cocokkan berdasarkan ID atau nama perangkat).</summary>
    public static (bool Ok, string? Err) SetDefaultOutput(string? idOrName)
    {
        string target = (idOrName ?? "").Trim();
        if (target.Length == 0) return (false, "Perangkat audio belum dipilih");
        var outputs = ListOutputs();
        if (outputs.Count == 0) return (false, "Tidak ada perangkat output audio aktif");

        var match = outputs.FirstOrDefault(x => string.Equals(x.Id, target, StringComparison.OrdinalIgnoreCase))
            ?? outputs.FirstOrDefault(x => string.Equals(x.Name, target, StringComparison.OrdinalIgnoreCase))
            ?? outputs.FirstOrDefault(x => x.Name.Contains(target, StringComparison.OrdinalIgnoreCase));
        if (match == null) return (false, $"Perangkat audio \"{target}\" tidak ditemukan");

        object? rawObj = null;
        try
        {
            var comType = Type.GetTypeFromCLSID(new Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9"));
            if (comType == null) return (false, "Antarmuka audio Windows tidak tersedia");
            rawObj = Activator.CreateInstance(comType);
            if (rawObj is not Native.IPolicyConfig cfg) return (false, "Antarmuka audio Windows tidak didukung");
            int hr0 = cfg.SetDefaultEndpoint(match.Id, 0); // eConsole
            int hr1 = cfg.SetDefaultEndpoint(match.Id, 1); // eMultimedia
            int hr2 = cfg.SetDefaultEndpoint(match.Id, 2); // eCommunications
            if (hr0 < 0 && hr1 < 0 && hr2 < 0)
                return (false, "Windows menolak perubahan perangkat output audio");
            return (true, null);
        }
        catch (Exception ex)
        {
            return (false, "Gagal ganti output audio: " + ex.Message);
        }
        finally
        {
            if (rawObj != null && Marshal.IsComObject(rawObj))
            {
                try { Marshal.ReleaseComObject(rawObj); } catch { }
            }
        }
    }

    public static List<MixerItem> Mixer()
    {
        var byAppDev = new Dictionary<string, (MixerItem Item, bool Active)>(StringComparer.OrdinalIgnoreCase);
        var activeApps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var seenPids = new HashSet<int>();
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                string defId = "";
                try
                {
                    using var def = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    defId = def.ID ?? "";
                }
                catch { }

                var devs = en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
                foreach (var d in devs)
                {
                    try
                    {
                        string devId = d.ID ?? "";
                        string devName = d.FriendlyName ?? "";
                        bool isDefDev = string.Equals(devId, defId, StringComparison.OrdinalIgnoreCase);
                        var sm = d.AudioSessionManager;
                        sm.RefreshSessions();
                        var ss = sm.Sessions;
                        for (int i = 0; i < ss.Count; i++)
                        {
                            try
                            {
                                var s = ss[i];
                                if (s.IsSystemSoundsSession)
                                {
                                    // Sertakan Suara Sistem hanya di perangkat output default agar daftar tetap rapi
                                    if (!isDefDev) continue;
                                    var sysKey = SystemSoundsName + "\u001F" + devId;
                                    if (!byAppDev.ContainsKey(sysKey))
                                    {
                                        var ssv = s.SimpleAudioVolume;
                                        byAppDev[sysKey] = (new MixerItem(0, SystemSoundsName, (int)Math.Round(ssv.Volume * 100), ssv.Mute, devName, devId), true);
                                    }
                                    continue;
                                }
                                uint pid = s.GetProcessID;
                                if (pid == 0) continue;
                                var st = s.State;
                                if (st == AudioSessionState.AudioSessionStateExpired) continue;
                                seenPids.Add((int)pid);
                                string name = ProcName((int)pid);
                                bool isAct = st == AudioSessionState.AudioSessionStateActive;
                                if (isAct) activeApps.Add(name);
                                string key = name + "\u001F" + devId;
                                if (byAppDev.TryGetValue(key, out var prev) && (prev.Active || !isAct)) continue;
                                var sv = s.SimpleAudioVolume;
                                byAppDev[key] = (new MixerItem((int)pid, name, (int)Math.Round(sv.Volume * 100), sv.Mute, devName, devId), isAct);
                            }
                            catch { }
                        }
                    }
                    catch { }
                    finally { d.Dispose(); }
                }
                // Bersihkan PID lama yang sudah tidak ada dari cache agar tidak pernah tertukar saat Windows daur ulang PID
                if (Names.Count > 0)
                {
                    var stale = Names.Keys.Where(k => !seenPids.Contains(k)).ToList();
                    foreach (var k in stale) Names.Remove(k);
                }
            }
            catch { }
        }
        // Bila aplikasi sedang aktif di satu perangkat output, sembunyikan sesi lama (inactive) aplikasi yg sama di perangkat lain.
        var res = new List<MixerItem>();
        foreach (var kv in byAppDev.Values)
        {
            if (!kv.Active && activeApps.Contains(kv.Item.Name)) continue;
            res.Add(kv.Item);
        }
        return res
            .OrderBy(x => x.Pid == 0 ? 1 : 0)
            .ThenBy(x => x.Name, StringComparer.OrdinalIgnoreCase)
            .ThenBy(x => x.Dev, StringComparer.OrdinalIgnoreCase)
            .ToList();
    }

    public static void SetApp(int pid, string? appName, string? devId, int? vol, bool? mute)
    {
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                bool wantSys = (pid == 0 && (string.IsNullOrWhiteSpace(appName) ||
                    string.Equals(appName.Trim(), SystemSoundsName, StringComparison.OrdinalIgnoreCase) ||
                    string.Equals(appName.Trim(), "System Sounds", StringComparison.OrdinalIgnoreCase)));
                string targetName = !string.IsNullOrWhiteSpace(appName) ? appName.Trim() : ProcName(pid);
                var devs = en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
                foreach (var d in devs)
                {
                    try
                    {
                        if (!string.IsNullOrEmpty(devId) && !string.Equals(d.ID, devId, StringComparison.OrdinalIgnoreCase))
                            continue;
                        var sm = d.AudioSessionManager;
                        sm.RefreshSessions();
                        var ss = sm.Sessions;
                        for (int i = 0; i < ss.Count; i++)
                        {
                            try
                            {
                                var s = ss[i];
                                if (s.IsSystemSoundsSession)
                                {
                                    if (!wantSys) continue;
                                    if (vol.HasValue) s.SimpleAudioVolume.Volume = Math.Clamp(vol.Value, 0, 100) / 100f;
                                    if (mute.HasValue) s.SimpleAudioVolume.Mute = mute.Value;
                                    continue;
                                }
                                if (wantSys) continue;
                                int spid = (int)s.GetProcessID;
                                if (spid == 0) continue;
                                string sname = ProcName(spid);
                                bool match = (pid > 0 && spid == pid)
                                    || string.Equals(sname, targetName, StringComparison.OrdinalIgnoreCase)
                                    || (pid <= 0 && targetName.Length >= 2 && sname.Contains(targetName, StringComparison.OrdinalIgnoreCase));
                                if (!match) continue;
                                if (vol.HasValue) s.SimpleAudioVolume.Volume = Math.Clamp(vol.Value, 0, 100) / 100f;
                                if (mute.HasValue) s.SimpleAudioVolume.Mute = mute.Value;
                            }
                            catch { }
                        }
                    }
                    catch { }
                    finally { d.Dispose(); }
                }
            }
            catch { }
        }
    }
}

/// <summary>
/// Penangkap audio sistem Windows berlatensi rendah (direct WASAPI AudioClient + AudioCaptureClient):
/// - Jalur utama v18.0: Opus 48 kHz Stereo 10 ms (480 sample/ch, 160 kbps VBR + In-Band FEC, ~200 B/paket, 8x lebih hemat Wi-Fi).
/// - Jalur cadangan: PCM 48 kHz Stereo 5 ms (PMA1) untuk kompatibilitas mundur penuh.
/// - Otomatis mengikuti perpindahan output audio default Windows (Earphone kabel &lt;-&gt; Speaker Bluetooth).
/// </summary>
sealed class AudioStreamer : IDisposable
{
    static readonly Guid SubtypeIeeeFloat = new("00000003-0000-0010-8000-00aa00389b71");
    public const int OpusFrameSamples = 480; // 10.0 ms pada 48 kHz

    readonly object gate = new();
    volatile Action<byte[], int, int>? onPcmPacket;
    volatile Action<byte[], int, int>? onOpusPacket;
    volatile Func<bool>? needPcmCheck;
    volatile Func<bool>? needOpusCheck;
    CancellationTokenSource? runCts;
    Thread? worker;
    int runGen;

    sealed class DevRef { public volatile string Id = ""; }

    sealed class Packetizer
    {
        public byte[] RawBuf = new byte[16384];
        public byte[] PktBuf = new byte[960];
        public int PktPos;
        public int PktBytes = 960;
        public int OutRate = 48000;
        public double RsPhase;
        public float PrevL, PrevR;

        // Buffer Opus 10 ms (480 frame stereo = 960 short)
        public readonly short[] OpusPcm = new short[OpusFrameSamples * 2];
        public int OpusPos;
        public readonly byte[] OpusOut = new byte[1024];
        public OpusEncoder? OpusEnc;
    }

    public bool IsRunning { get { lock (gate) return runCts != null && !runCts.IsCancellationRequested; } }

    public void Start(
        Action<byte[], int, int> pcmCallback,
        Action<byte[], int, int>? opusCallback = null,
        Func<bool>? needPcm = null,
        Func<bool>? needOpus = null)
    {
        lock (gate)
        {
            onPcmPacket = pcmCallback;
            onOpusPacket = opusCallback;
            needPcmCheck = needPcm;
            needOpusCheck = needOpus;
            if (runCts != null && !runCts.IsCancellationRequested && worker != null && worker.IsAlive) return;
            try { runCts?.Cancel(); } catch { }
            int myGen = Interlocked.Increment(ref runGen);
            var cts = new CancellationTokenSource();
            runCts = cts;
            var th = new Thread(() => CaptureLoop(cts, myGen))
            {
                Name = "PCRemote.AudioLoopback",
                IsBackground = true,
                Priority = ThreadPriority.Highest,
            };
            worker = th;
            th.Start();
        }
    }

    public void Stop()
    {
        CancellationTokenSource? old;
        lock (gate)
        {
            Interlocked.Increment(ref runGen);
            old = runCts;
            runCts = null;
        }
        // Cancel di luar lock (tanpa Dispose di sini agar CaptureLoop tidak kena ObjectDisposedException!)
        if (old != null)
        {
            try { old.Cancel(); } catch { }
        }
    }

    void CaptureLoop(CancellationTokenSource ownCts, int myGen)
    {
        var ct = ownCts.Token;
        uint mmIdx = 0;
        IntPtr hMmcss = IntPtr.Zero;
        try { hMmcss = Native.AvSetMmThreadCharacteristicsW("Pro Audio", ref mmIdx); } catch { }

        IntPtr hTimer = Native.CreateWaitableTimerExW(
            IntPtr.Zero, null, Native.CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, Native.TIMER_ALL_ACCESS);
        bool highRes = hTimer != IntPtr.Zero;
        bool periodSet = false;
        if (!highRes) { try { Native.timeBeginPeriod(1); periodSet = true; } catch { } }
        var st = new Packetizer();
        try
        {
            var enc = OpusEncoder.Create(48000, 2, OpusApplication.OPUS_APPLICATION_AUDIO);
            enc.Bitrate = 128000; // 128 kbps stereo transparan (~160 B/10ms), cocok untuk RED 2x piggyback anti-dropout Wi-Fi
            enc.Complexity = 5;
            enc.UseVBR = true;
            st.OpusEnc = enc;
        }
        catch { st.OpusEnc = null; }

        // Pantau perubahan perangkat audio default di task terpisah agar thread penangkap audio TIDAK PERNAH
        // terhambat 5-25 ms oleh panggilan COM IPC ke Windows AudioSrv.
        var watchedDev = new DevRef();
        _ = Task.Run(async () =>
        {
            while (!ct.IsCancellationRequested)
            {
                try
                {
                    using var wen = new MMDeviceEnumerator();
                    using var wdef = wen.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    watchedDev.Id = wdef.ID ?? "";
                }
                catch { watchedDev.Id = ""; }
                try { await Task.Delay(1000, ct); } catch { break; }
            }
        });

        try
        {
            while (!ct.IsCancellationRequested)
            {
                MMDevice? dev = null;
                AudioClient? ac = null;
                AudioCaptureClient? cap = null;
                try
                {
                    using var en = new MMDeviceEnumerator();
                    dev = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    string curDevId = dev.ID ?? "";
                    watchedDev.Id = curDevId;
                    ac = dev.AudioClient;
                    var fmt = ac.MixFormat;

                    // Buffer WASAPI 60 ms (600.000 x 100 ns): aman dari burst speaker Bluetooth A2DP & tetap ditarik tiap 2.5 ms!
                    ac.Initialize(AudioClientShareMode.Shared, AudioClientStreamFlags.Loopback, 600_000, 0, fmt, Guid.Empty);
                    cap = ac.AudioCaptureClient;

                    // Selalu keluarkan 48 kHz stereo (240 frame = 5.0 ms): selaras native FastMixer speaker Xiaomi 14T / Android 16
                    // sehingga perpindahan Earphone 48 kHz <-> Speaker Bluetooth 44.1 kHz bebas klik & tanpa rebuild AudioTrack!
                    st.OutRate = 48000;
                    int pktFrames = 240;
                    st.PktBytes = pktFrames * 4;
                    if (st.PktBuf.Length < st.PktBytes) st.PktBuf = new byte[st.PktBytes];
                    st.PktPos = 0;
                    st.OpusPos = 0;
                    st.RsPhase = 0;
                    st.PrevL = 0; st.PrevR = 0;

                    bool isFloat = fmt.Encoding == WaveFormatEncoding.IeeeFloat ||
                        (fmt is WaveFormatExtensible ext && ext.SubFormat == SubtypeIeeeFloat);
                    int bits = fmt.BitsPerSample;
                    int ch = Math.Max(1, fmt.Channels);
                    int inRate = Math.Max(8000, fmt.SampleRate);
                    int frameBytes = Math.Max(1, (bits / 8) * ch);

                    ac.Start();

                    while (!ct.IsCancellationRequested)
                    {
                        int packetFrames = cap.GetNextPacketSize();
                        while (packetFrames > 0 && !ct.IsCancellationRequested)
                        {
                            IntPtr ptr = cap.GetBuffer(out int frames, out AudioClientBufferFlags flags);
                            try
                            {
                                if (frames > 0)
                                {
                                    int bytes = frames * frameBytes;
                                    if ((flags & AudioClientBufferFlags.Silent) == 0)
                                    {
                                        if (st.RawBuf.Length < bytes) st.RawBuf = new byte[bytes];
                                        Marshal.Copy(ptr, st.RawBuf, 0, bytes);
                                        ProcessFrames(st, st.RawBuf, frames, inRate, ch, bits, isFloat, myGen);
                                    }
                                    else
                                    {
                                        EmitSilentFrames(st, frames, inRate, myGen);
                                    }
                                }
                            }
                            finally
                            {
                                cap.ReleaseBuffer(frames);
                            }
                            packetFrames = cap.GetNextPacketSize();
                        }

                        // Cek perpindahan output default secara non-blocking (1 nanodetik, bebas jitter)
                        string latestId = watchedDev.Id;
                        if (latestId.Length > 0 && !string.Equals(latestId, curDevId, StringComparison.OrdinalIgnoreCase))
                            break;

                        WaitTick(hTimer, highRes);
                    }
                }
                catch
                {
                    if (ct.IsCancellationRequested) break;
                    try { ct.WaitHandle.WaitOne(250); } catch { break; }
                }
                finally
                {
                    try { ac?.Stop(); } catch { }
                    try { cap?.Dispose(); } catch { }
                    try { ac?.Dispose(); } catch { }
                    try { dev?.Dispose(); } catch { }
                }
            }
        }
        finally
        {
            if (highRes) Native.CloseHandle(hTimer);
            if (periodSet) { try { Native.timeEndPeriod(1); } catch { } }
            if (hMmcss != IntPtr.Zero) { try { Native.AvRevertMmThreadCharacteristics(hMmcss); } catch { } }
            try { ownCts.Dispose(); } catch { }
        }
    }

    static void WaitTick(IntPtr hTimer, bool highRes)
    {
        if (highRes)
        {
            long due = -25_000; // 2.5 ms (400 Hz) -> varians keterlambatan paket sangat minimal
            Native.SetWaitableTimer(hTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false);
            Native.WaitForSingleObject(hTimer, 20);
        }
        else
        {
            Thread.Sleep(2);
        }
    }

    static float ReadSample(byte[] buf, int off, bool isFloat, int bits)
    {
        if (isFloat && bits == 32) return BitConverter.ToSingle(buf, off);
        if (bits == 16) return BinaryPrimitives.ReadInt16LittleEndian(buf.AsSpan(off, 2)) / 32768f;
        if (bits == 24)
        {
            int v = buf[off] | (buf[off + 1] << 8) | ((sbyte)buf[off + 2] << 16);
            return v / 8388608f;
        }
        if (bits == 32) return BinaryPrimitives.ReadInt32LittleEndian(buf.AsSpan(off, 4)) / 2147483648f;
        return 0f;
    }

    void EmitStereo(Packetizer st, float l, float r, int myGen)
    {
        short sl = (short)Math.Clamp((int)MathF.Round(l * 32767f), short.MinValue, short.MaxValue);
        short sr = (short)Math.Clamp((int)MathF.Round(r * 32767f), short.MinValue, short.MaxValue);

        st.PktBuf[st.PktPos++] = (byte)(sl & 0xFF);
        st.PktBuf[st.PktPos++] = (byte)((sl >> 8) & 0xFF);
        st.PktBuf[st.PktPos++] = (byte)(sr & 0xFF);
        st.PktBuf[st.PktPos++] = (byte)((sr >> 8) & 0xFF);

        st.OpusPcm[st.OpusPos++] = sl;
        st.OpusPcm[st.OpusPos++] = sr;

        if (st.PktPos >= st.PktBytes)
        {
            if (Volatile.Read(ref runGen) == myGen && (needPcmCheck == null || needPcmCheck()))
                onPcmPacket?.Invoke(st.PktBuf, st.PktBytes, st.OutRate);
            st.PktPos = 0;
        }

        if (st.OpusPos >= OpusFrameSamples * 2)
        {
            st.OpusPos = 0;
            var enc = st.OpusEnc;
            var cb = onOpusPacket;
            if (enc != null && cb != null && Volatile.Read(ref runGen) == myGen && (needOpusCheck == null || needOpusCheck()))
            {
                try
                {
                    int encoded = enc.Encode(st.OpusPcm, 0, OpusFrameSamples, st.OpusOut, 0, st.OpusOut.Length);
                    if (encoded > 0) cb(st.OpusOut, encoded, OpusFrameSamples);
                }
                catch { }
            }
        }
    }

    void EmitSilentFrames(Packetizer st, int frames, int inRate, int myGen)
    {
        int outFrames = inRate == st.OutRate ? frames : (int)Math.Round(frames * (double)st.OutRate / inRate);
        for (int i = 0; i < outFrames; i++) EmitStereo(st, 0f, 0f, myGen);
        st.PrevL = 0; st.PrevR = 0;
    }

    void ProcessFrames(Packetizer st, byte[] buf, int frames, int inRate, int ch, int bits, bool isFloat, int myGen)
    {
        int bps = bits / 8;
        int frameBytes = bps * ch;
        if (inRate == st.OutRate)
        {
            for (int i = 0; i < frames; i++)
            {
                ReadStereo(buf, i * frameBytes, ch, bps, bits, isFloat, out float l, out float r);
                EmitStereo(st, l, r, myGen);
            }
        }
        else
        {
            double step = (double)inRate / st.OutRate;
            double pos = st.RsPhase;
            while (pos < frames)
            {
                int idx = (int)pos;
                float frac = (float)(pos - idx);
                float l0, r0, l1, r1;
                if (idx == 0)
                {
                    l0 = st.PrevL; r0 = st.PrevR;
                    ReadStereo(buf, 0, ch, bps, bits, isFloat, out l1, out r1);
                }
                else
                {
                    ReadStereo(buf, (idx - 1) * frameBytes, ch, bps, bits, isFloat, out l0, out r0);
                    ReadStereo(buf, idx * frameBytes, ch, bps, bits, isFloat, out l1, out r1);
                }
                EmitStereo(st, l0 + (l1 - l0) * frac, r0 + (r1 - r0) * frac, myGen);
                pos += step;
            }
            st.RsPhase = pos - frames;
            ReadStereo(buf, (frames - 1) * frameBytes, ch, bps, bits, isFloat, out st.PrevL, out st.PrevR);
        }
    }

    static void ReadStereo(byte[] buf, int o, int ch, int bps, int bits, bool isFloat, out float l, out float r)
    {
        if (ch == 1)
        {
            l = ReadSample(buf, o, isFloat, bits);
            r = l;
        }
        else if (ch >= 6)
        {
            float fl = ReadSample(buf, o, isFloat, bits);
            float fr = ReadSample(buf, o + bps, isFloat, bits);
            float fc = ReadSample(buf, o + bps * 2, isFloat, bits) * 0.707f;
            l = Math.Clamp(fl + fc, -1f, 1f);
            r = Math.Clamp(fr + fc, -1f, 1f);
        }
        else
        {
            l = ReadSample(buf, o, isFloat, bits);
            r = ReadSample(buf, o + bps, isFloat, bits);
        }
    }

    public void Dispose() => Stop();
}

/// <summary>
/// Pemutar efek suara (Soundboard) monofonik ber-generasi untuk Windows memakai NAudio (MP3, WAV, M4A, AAC, WMA, AIFF).
/// Memutar langsung ke output audio aktif PC (Earphone / Speaker / Bluetooth) tanpa perlu driver tambahan.
/// Klip dari HP di-cache lokal di %AppData%\PCRemote\sounds sehingga pemutaran berikutnya instan (&lt; 10 ms).
/// </summary>
static class Soundboard
{
    static readonly string Dir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "PCRemote", "sounds");
    static readonly HashSet<string> AllowedExt = new(StringComparer.OrdinalIgnoreCase)
    {
        ".mp3", ".wav", ".m4a", ".aac", ".wma", ".aiff", ".flac", ".ogg",
    };
    static readonly object Gate = new();
    static ClipHandle? current;
    static long playGen;
    public static event Action<bool, string, string, int>? StateChanged;

    static void EmitState(bool playing, string id, string name, int durMs)
    {
        try { StateChanged?.Invoke(playing, id, name, durMs); } catch { }
    }

    sealed class ClipHandle
    {
        public readonly WaveOutEvent Out;
        public readonly IDisposable Reader;
        public readonly TaskCompletionSource<bool> Done = new(TaskCreationOptions.RunContinuationsAsynchronously);
        int disposed;

        public ClipHandle(WaveOutEvent o, IDisposable r) { Out = o; Reader = r; }

        public void DisposeOnce()
        {
            if (Interlocked.Exchange(ref disposed, 1) != 0) return;
            Done.TrySetResult(true);
            try { Out.Stop(); } catch { }
            try { Out.Dispose(); } catch { }
            try { Reader.Dispose(); } catch { }
        }
    }

    static string CleanId(string? id)
    {
        if (string.IsNullOrWhiteSpace(id)) return "";
        var chars = id.Where(c => char.IsAsciiLetterOrDigit(c) || c == '_' || c == '-').Take(64).ToArray();
        return new string(chars);
    }

    static string CleanExt(string? ext)
    {
        if (string.IsNullOrWhiteSpace(ext)) return ".mp3";
        string e = ext.Trim().ToLowerInvariant();
        if (!e.StartsWith('.')) e = "." + e;
        return AllowedExt.Contains(e) ? e : ".mp3";
    }

    public static List<string> CachedIds()
    {
        try
        {
            if (!Directory.Exists(Dir)) return new List<string>();
            return Directory.EnumerateFiles(Dir)
                .Select(Path.GetFileNameWithoutExtension)
                .Where(n => !string.IsNullOrEmpty(n))
                .Distinct(StringComparer.OrdinalIgnoreCase)
                .ToList()!;
        }
        catch { return new List<string>(); }
    }

    public static (bool Ok, string? Err) Save(string? id, string? ext, string? b64)
    {
        string cid = CleanId(id);
        if (cid.Length == 0) return (false, "ID suara tidak valid");
        if (string.IsNullOrWhiteSpace(b64)) return (false, "Data suara kosong");
        try
        {
            byte[] bytes = Convert.FromBase64String(b64);
            if (bytes.Length == 0 || bytes.Length > 5 * 1024 * 1024)
                return (false, "Ukuran file suara terlalu besar (maks 5 MB)");
            Directory.CreateDirectory(Dir);
            foreach (var old in Directory.EnumerateFiles(Dir, cid + ".*"))
                try { File.Delete(old); } catch { }
            string path = Path.Combine(Dir, cid + CleanExt(ext));
            File.WriteAllBytes(path, bytes);
            return (true, null);
        }
        catch (Exception ex)
        {
            return (false, "Gagal menyimpan suara: " + ex.Message);
        }
    }

    static string? ResolvePath(string? idOrPath)
    {
        if (string.IsNullOrWhiteSpace(idOrPath)) return null;
        string s = idOrPath.Trim();
        if (File.Exists(s) && AllowedExt.Contains(Path.GetExtension(s))) return s;
        string cid = CleanId(s);
        if (cid.Length == 0 || !Directory.Exists(Dir)) return null;
        try { return Directory.EnumerateFiles(Dir, cid + ".*").FirstOrDefault(); }
        catch { return null; }
    }

    public static (bool Ok, string? Err) Play(string? idOrPath, int volumePct = 100, string? label = null) =>
        Play(idOrPath, volumePct, label, out _);

    public static (bool Ok, string? Err) Play(string? idOrPath, int volumePct, string? label, out Task playbackDone)
    {
        playbackDone = Task.CompletedTask;
        string? path = ResolvePath(idOrPath);
        if (path == null) return (false, "File suara belum tersedia di PC");
        float vol = Math.Clamp(volumePct, 0, 100) / 100f;
        string cid = CleanId(idOrPath);
        string clipName = !string.IsNullOrWhiteSpace(label) ? label.Trim() : (Path.GetFileNameWithoutExtension(path) ?? "Suara");

        // Monofonik ber-generasi: langsung hentikan suara lama dan cegah suara double/bertumpuk saat ditekan cepat
        long myGen = Interlocked.Increment(ref playGen);
        ClipHandle? oldNow;
        lock (Gate) { oldNow = current; current = null; }
        if (oldNow != null) _ = Task.Run(oldNow.DisposeOnce);

        WaveStream? reader = null;
        WaveOutEvent? output = null;
        try
        {
            try
            {
                reader = new AudioFileReader(path) { Volume = vol };
            }
            catch
            {
                reader = new MediaFoundationReader(path);
            }

            int durMs = 0;
            try { durMs = (int)Math.Clamp(reader.TotalTime.TotalMilliseconds, 0, 3_600_000); } catch { }

            ISampleProvider provider = reader.ToSampleProvider();
            if (reader is not AudioFileReader)
            {
                provider = new NAudio.Wave.SampleProviders.VolumeSampleProvider(provider) { Volume = vol };
            }

            output = new WaveOutEvent { DesiredLatency = 60 };
            output.Init(provider);
            var handle = new ClipHandle(output, reader);

            bool stale = false;
            ClipHandle? replaced = null;
            lock (Gate)
            {
                if (Volatile.Read(ref playGen) != myGen)
                {
                    stale = true;
                }
                else
                {
                    replaced = current;
                    current = handle;
                }
            }
            if (replaced != null) _ = Task.Run(replaced.DisposeOnce);
            if (stale)
            {
                handle.DisposeOnce();
                return (true, null);
            }

            output.PlaybackStopped += (_, _) =>
            {
                bool wasCurrent = false;
                lock (Gate)
                {
                    if (ReferenceEquals(current, handle))
                    {
                        current = null;
                        wasCurrent = true;
                    }
                }
                handle.Done.TrySetResult(true);
                if (wasCurrent) EmitState(false, "", "", 0);
                _ = Task.Run(handle.DisposeOnce);
            };
            playbackDone = handle.Done.Task;
            output.Play();
            EmitState(true, cid, clipName, durMs);
            return (true, null);
        }
        catch (Exception ex)
        {
            try { output?.Dispose(); } catch { }
            try { reader?.Dispose(); } catch { }
            EmitState(false, "", "", 0);
            return (false, "Gagal memutar suara: " + ex.Message);
        }
    }

    public static async Task WaitCurrentAsync(int timeoutMs, CancellationToken ct)
    {
        ClipHandle? cur;
        lock (Gate) cur = current;
        if (cur == null) return;
        int wait = Math.Clamp(timeoutMs, 200, 300_000);
        try
        {
            await Task.WhenAny(cur.Done.Task, Task.Delay(wait, ct));
        }
        catch (OperationCanceledException) { throw; }
        catch { }
    }

    public static void StopAll()
    {
        Interlocked.Increment(ref playGen);
        ClipHandle? old;
        lock (Gate)
        {
            old = current;
            current = null;
        }
        old?.DisposeOnce();
        EmitState(false, "", "", 0);
    }
}
