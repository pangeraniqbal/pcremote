using System.Buffers.Binary;
using System.Diagnostics;
using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using NAudio.Wave;

namespace PCRemote;

record AudioSnap(int Vol, bool Muted, string Mic);
record MixerItem(int Pid, string Name, int Vol, bool Muted, string Dev, string DevId);

/// <summary>
/// Volume master, mute mic semua perangkat, dan mixer per-aplikasi di SEMUA perangkat output aktif (WASAPI).
/// Objek COM dibuat per-panggilan supaya aman dipakai dari thread mana pun.
/// </summary>
static class AudioController
{
    static readonly object Gate = new();
    static readonly Dictionary<int, string> Names = new();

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

    // ---- Mixer per-aplikasi ----
    static string ProcName(int pid)
    {
        if (Names.TryGetValue(pid, out var n)) return n;
        try
        {
            using var p = Process.GetProcessById(pid);
            n = p.ProcessName;
            try
            {
                var desc = p.MainModule?.FileVersionInfo.FileDescription;
                if (!string.IsNullOrWhiteSpace(desc)) n = desc!;
            }
            catch { }
        }
        catch { n = "PID " + pid; }
        if (Names.Count > 300) Names.Clear();
        return Names[pid] = n!;
    }

    public static List<MixerItem> Mixer()
    {
        var byAppDev = new Dictionary<string, (MixerItem Item, bool Active)>(StringComparer.OrdinalIgnoreCase);
        var activeApps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                var devs = en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
                foreach (var d in devs)
                {
                    try
                    {
                        string devId = d.ID ?? "";
                        string devName = d.FriendlyName ?? "";
                        var sm = d.AudioSessionManager;
                        sm.RefreshSessions();
                        var ss = sm.Sessions;
                        for (int i = 0; i < ss.Count; i++)
                        {
                            try
                            {
                                var s = ss[i];
                                if (s.IsSystemSoundsSession) continue;
                                uint pid = s.GetProcessID;
                                if (pid == 0) continue;
                                var st = s.State;
                                if (st == AudioSessionState.AudioSessionStateExpired) continue;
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
            .OrderBy(x => x.Name, StringComparer.OrdinalIgnoreCase)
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
                string targetName = !string.IsNullOrWhiteSpace(appName) ? appName! : ProcName(pid);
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
                                if (s.IsSystemSoundsSession) continue;
                                int spid = (int)s.GetProcessID;
                                if (spid == 0) continue;
                                if (spid != pid && !string.Equals(ProcName(spid), targetName, StringComparison.OrdinalIgnoreCase)) continue;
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
/// Penangkap audio sistem Windows berlatensi rendah (direct WASAPI AudioClient + AudioCaptureClient).
/// - Buffer WASAPI 40 ms + polling timer presisi 4 ms (bebas buffer overflow &amp; bebas deadlock saat Stop/Restart).
/// - Otomatis mengikuti perpindahan output audio default Windows (Speaker &lt;-&gt; Headset).
/// - Menghasilkan paket 5 ms Stereo 16-bit PCM (48 kHz / 44.1 kHz, &lt; 1000 byte tanpa fragmentasi UDP).
/// </summary>
sealed class AudioStreamer : IDisposable
{
    static readonly Guid SubtypeIeeeFloat = new("00000003-0000-0010-8000-00aa00389b71");

    readonly object gate = new();
    volatile Action<byte[], int, int>? onPacket;
    CancellationTokenSource? runCts;
    Thread? worker;

    sealed class Packetizer
    {
        public byte[] RawBuf = new byte[16384];
        public byte[] PktBuf = new byte[960];
        public int PktPos;
        public int PktBytes = 960;
        public int OutRate = 48000;
        public double RsPhase;
        public float PrevL, PrevR;
    }

    public bool IsRunning { get { lock (gate) return runCts != null && !runCts.IsCancellationRequested; } }

    public void Start(Action<byte[], int, int> packetCallback)
    {
        lock (gate)
        {
            onPacket = packetCallback;
            if (runCts != null && !runCts.IsCancellationRequested && worker != null && worker.IsAlive) return;
            try { runCts?.Cancel(); } catch { }
            var cts = new CancellationTokenSource();
            runCts = cts;
            var th = new Thread(() => CaptureLoop(cts.Token))
            {
                Name = "PCRemote.AudioLoopback",
                IsBackground = true,
                Priority = ThreadPriority.AboveNormal,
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
            old = runCts;
            runCts = null;
        }
        // Cancel di luar lock -> TIDAK PERNAH deadlock atau memblokir thread server/UDP!
        if (old != null)
        {
            try { old.Cancel(); } catch { }
            try { old.Dispose(); } catch { }
        }
    }

    void CaptureLoop(CancellationToken ct)
    {
        IntPtr hTimer = Native.CreateWaitableTimerExW(
            IntPtr.Zero, null, Native.CREATE_WAITABLE_TIMER_HIGH_RESOLUTION, Native.TIMER_ALL_ACCESS);
        bool highRes = hTimer != IntPtr.Zero;
        bool periodSet = false;
        if (!highRes) { try { Native.timeBeginPeriod(1); periodSet = true; } catch { } }
        var st = new Packetizer();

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
                    ac = dev.AudioClient;
                    var fmt = ac.MixFormat;

                    // Buffer WASAPI 40 ms (400.000 x 100 ns): aman dari overflow namun ditarik tiap 4 ms!
                    ac.Initialize(AudioClientShareMode.Shared, AudioClientStreamFlags.Loopback, 400_000, 0, fmt, Guid.Empty);
                    cap = ac.AudioCaptureClient;

                    st.OutRate = fmt.SampleRate == 44100 ? 44100 : 48000;
                    int pktFrames = st.OutRate == 44100 ? 220 : 240; // ~5.0 ms per paket
                    st.PktBytes = pktFrames * 4;
                    if (st.PktBuf.Length < st.PktBytes) st.PktBuf = new byte[st.PktBytes];
                    st.PktPos = 0;
                    st.RsPhase = 0;
                    st.PrevL = 0; st.PrevR = 0;

                    bool isFloat = fmt.Encoding == WaveFormatEncoding.IeeeFloat ||
                        (fmt is WaveFormatExtensible ext && ext.SubFormat == SubtypeIeeeFloat);
                    int bits = fmt.BitsPerSample;
                    int ch = Math.Max(1, fmt.Channels);
                    int inRate = Math.Max(8000, fmt.SampleRate);
                    int frameBytes = Math.Max(1, (bits / 8) * ch);

                    ac.Start();
                    long lastDevCheck = Environment.TickCount64;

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
                                        ProcessFrames(st, st.RawBuf, frames, inRate, ch, bits, isFloat);
                                    }
                                    else
                                    {
                                        EmitSilentFrames(st, frames, inRate);
                                    }
                                }
                            }
                            finally
                            {
                                cap.ReleaseBuffer(frames);
                            }
                            packetFrames = cap.GetNextPacketSize();
                        }

                        // Periksa tiap 500 ms apakah perangkat output default Windows berganti (mis. headset dicolok/dicabut)
                        long now = Environment.TickCount64;
                        if (now - lastDevCheck >= 500)
                        {
                            lastDevCheck = now;
                            try
                            {
                                using var def = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                                if (!string.Equals(def.ID, curDevId, StringComparison.OrdinalIgnoreCase))
                                    break; // pindah mulus ke perangkat output baru
                            }
                            catch { break; }
                        }

                        WaitTick(hTimer, highRes);
                    }
                }
                catch
                {
                    if (ct.IsCancellationRequested) break;
                    ct.WaitHandle.WaitOne(250);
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
        }
    }

    static void WaitTick(IntPtr hTimer, bool highRes)
    {
        if (highRes)
        {
            long due = -40_000; // 4.0 ms (250 Hz)
            Native.SetWaitableTimer(hTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false);
            Native.WaitForSingleObject(hTimer, 20);
        }
        else
        {
            Thread.Sleep(4);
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

    void EmitStereo(Packetizer st, float l, float r)
    {
        short sl = (short)Math.Clamp((int)MathF.Round(l * 32767f), short.MinValue, short.MaxValue);
        short sr = (short)Math.Clamp((int)MathF.Round(r * 32767f), short.MinValue, short.MaxValue);
        st.PktBuf[st.PktPos++] = (byte)(sl & 0xFF);
        st.PktBuf[st.PktPos++] = (byte)((sl >> 8) & 0xFF);
        st.PktBuf[st.PktPos++] = (byte)(sr & 0xFF);
        st.PktBuf[st.PktPos++] = (byte)((sr >> 8) & 0xFF);

        if (st.PktPos >= st.PktBytes)
        {
            onPacket?.Invoke(st.PktBuf, st.PktBytes, st.OutRate);
            st.PktPos = 0;
        }
    }

    void EmitSilentFrames(Packetizer st, int frames, int inRate)
    {
        int outFrames = inRate == st.OutRate ? frames : (int)Math.Round(frames * (double)st.OutRate / inRate);
        for (int i = 0; i < outFrames; i++) EmitStereo(st, 0f, 0f);
        st.PrevL = 0; st.PrevR = 0;
    }

    void ProcessFrames(Packetizer st, byte[] buf, int frames, int inRate, int ch, int bits, bool isFloat)
    {
        int bps = bits / 8;
        int frameBytes = bps * ch;
        if (inRate == st.OutRate)
        {
            for (int i = 0; i < frames; i++)
            {
                ReadStereo(buf, i * frameBytes, ch, bps, bits, isFloat, out float l, out float r);
                EmitStereo(st, l, r);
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
                EmitStereo(st, l0 + (l1 - l0) * frac, r0 + (r1 - r0) * frac);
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
