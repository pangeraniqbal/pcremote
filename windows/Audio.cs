using System.Buffers.Binary;
using System.Diagnostics;
using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using NAudio.Wave;
using NAudio.Wave.SampleProviders;

namespace PCRemote;

record AudioSnap(int Vol, bool Muted, string Mic);
record MixerItem(int Pid, string Name, int Vol, bool Muted, string Dev, string DevId);
record SoundMicSnap(bool Installed, bool Enabled, bool Monitor, bool Passthrough, string CableName, string MicName, bool BridgeActive);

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
    }

    public bool IsRunning { get { lock (gate) return runCts != null && !runCts.IsCancellationRequested; } }

    public void Start(Action<byte[], int, int> packetCallback)
    {
        lock (gate)
        {
            onPacket = packetCallback;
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

                    // Buffer WASAPI 40 ms (400.000 x 100 ns): aman dari overflow & ditarik tiap 2.5 ms!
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

        if (st.PktPos >= st.PktBytes)
        {
            if (Volatile.Read(ref runGen) == myGen) onPacket?.Invoke(st.PktBuf, st.PktBytes, st.OutRate);
            st.PktPos = 0;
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
/// Konverter jumlah kanal ringan (mono/stereo/multikanal) agar semua klip audio dan mikrofon
/// selalu cocok dengan MixFormat perangkat WASAPI tujuan (termasuk VB-Cable / VoiceMeeter).
/// </summary>
sealed class ChannelMapSampleProvider : ISampleProvider
{
    readonly ISampleProvider src;
    readonly int inCh, outCh;
    float[] tmp = Array.Empty<float>();

    public WaveFormat WaveFormat { get; }

    public ChannelMapSampleProvider(ISampleProvider source, int outChannels)
    {
        src = source;
        inCh = Math.Max(1, source.WaveFormat.Channels);
        outCh = Math.Max(1, outChannels);
        WaveFormat = WaveFormat.CreateIeeeFloatWaveFormat(source.WaveFormat.SampleRate, outCh);
    }

    public int Read(float[] buffer, int offset, int count)
    {
        int framesReq = count / outCh;
        if (framesReq <= 0) return 0;
        int srcReq = framesReq * inCh;
        if (tmp.Length < srcReq) tmp = new float[srcReq];
        int readSamples = src.Read(tmp, 0, srcReq);
        int frames = readSamples / inCh;
        for (int f = 0; f < frames; f++)
        {
            int si = f * inCh;
            int di = offset + f * outCh;
            if (inCh == 1)
            {
                float v = tmp[si];
                for (int c = 0; c < outCh; c++) buffer[di + c] = v;
            }
            else if (outCh == 1)
            {
                float sum = 0f;
                for (int c = 0; c < inCh; c++) sum += tmp[si + c];
                buffer[di] = sum / inCh;
            }
            else
            {
                int copy = Math.Min(inCh, outCh);
                for (int c = 0; c < copy; c++) buffer[di + c] = tmp[si + c];
                for (int c = copy; c < outCh; c++) buffer[di + c] = 0f;
            }
        }
        return frames * outCh;
    }
}

/// <summary>
/// Jembatan suara mikrofon fisik asli -> Virtual Audio Cable Input (WASAPI shared low-latency).
/// Sehingga saat pengguna memilih "CABLE Output" sebagai mikrofon di Discord / Game / Call,
/// lawan bicara mendengar suara mikrofon asli pengguna DAN klip Soundboard secara bersamaan.
/// </summary>
sealed class MicPassthrough
{
    readonly object gate = new();
    WasapiCapture? cap;
    WasapiOut? play;
    MMDevice? micDev;
    MMDevice? cableDev;
    string activeMicName = "";
    string activeCableName = "";
    public event Action? StoppedUnexpectedly;

    public bool IsActive { get { lock (gate) return cap != null && play != null; } }
    public string ActiveMicName { get { lock (gate) return activeMicName; } }
    public string ActiveCableName { get { lock (gate) return activeCableName; } }

    public bool Start(MMDevice realMic, MMDevice virtualCable)
    {
        Stop();
        WasapiCapture? newCap = null;
        WasapiOut? newPlay = null;
        try
        {
            newCap = new WasapiCapture(realMic, true, 20);
            var buf = new BufferedWaveProvider(newCap.WaveFormat)
            {
                DiscardOnBufferOverflow = true,
                ReadFully = true,
                BufferDuration = TimeSpan.FromMilliseconds(160),
            };

            var mixFmt = virtualCable.AudioClient.MixFormat;
            ISampleProvider sp = Soundboard.MatchFormat(buf.ToSampleProvider(), mixFmt);
            newPlay = new WasapiOut(virtualCable, AudioClientShareMode.Shared, true, 30);
            newPlay.Init(sp.ToWaveProvider());

            newCap.DataAvailable += (_, e) =>
            {
                if (e.BytesRecorded <= 0) return;
                try
                {
                    // Cegah akumulasi drift clock antar perangkat USB mic <-> VB-Cable (jaga latensi < 50 ms)
                    if (buf.BufferedDuration.TotalMilliseconds > 70) buf.ClearBuffer();
                    buf.AddSamples(e.Buffer, 0, e.BytesRecorded);
                }
                catch { }
            };

            newCap.RecordingStopped += (_, e) =>
            {
                if (e.Exception == null) return;
                bool wasMine = false;
                lock (gate)
                {
                    if (ReferenceEquals(cap, newCap)) wasMine = true;
                }
                if (wasMine)
                {
                    _ = Task.Run(() =>
                    {
                        Stop();
                        try { StoppedUnexpectedly?.Invoke(); } catch { }
                    });
                }
            };

            string mName = "";
            string cName = "";
            try { mName = realMic.FriendlyName ?? ""; } catch { }
            try { cName = virtualCable.FriendlyName ?? ""; } catch { }

            newPlay.Play();
            newCap.StartRecording();

            lock (gate)
            {
                cap = newCap;
                play = newPlay;
                micDev = realMic;
                cableDev = virtualCable;
                activeMicName = mName;
                activeCableName = cName;
            }
            return true;
        }
        catch
        {
            try { newCap?.StopRecording(); } catch { }
            try { newCap?.Dispose(); } catch { }
            try { newPlay?.Stop(); } catch { }
            try { newPlay?.Dispose(); } catch { }
            try { realMic.Dispose(); } catch { }
            try { virtualCable.Dispose(); } catch { }
            return false;
        }
    }

    public void Stop()
    {
        WasapiCapture? c;
        WasapiOut? p;
        MMDevice? m;
        MMDevice? v;
        lock (gate)
        {
            c = cap; cap = null;
            p = play; play = null;
            m = micDev; micDev = null;
            v = cableDev; cableDev = null;
            activeMicName = "";
            activeCableName = "";
        }
        try { c?.StopRecording(); } catch { }
        try { c?.Dispose(); } catch { }
        try { p?.Stop(); } catch { }
        try { p?.Dispose(); } catch { }
        try { m?.Dispose(); } catch { }
        try { v?.Dispose(); } catch { }
    }
}

/// <summary>
/// Pemutar efek suara (Soundboard) monofonik ber-generasi untuk Windows memakai NAudio (MP3, WAV, M4A, AAC, WMA, AIFF).
/// Mendukung dual-output: kirim langsung ke Virtual Audio Cable (VB-Cable / VoiceMeeter -> masuk Mic Discord/Game/Call)
/// sekaligus monitor di speaker/headset PC + passthrough mikrofon fisik asli.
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
    static readonly object MicGate = new();
    static readonly MicPassthrough Bridge = new();
    static Config? cfg;
    static ClipHandle? current;
    static long playGen;
    public static event Action<bool, string, string, int>? StateChanged;
    public static event Action<SoundMicSnap>? MicChanged;

    static Soundboard()
    {
        Bridge.StoppedUnexpectedly += () => EmitMicChanged();
    }

    static void EmitState(bool playing, string id, string name, int durMs)
    {
        try { StateChanged?.Invoke(playing, id, name, durMs); } catch { }
    }

    static void EmitMicChanged()
    {
        try { MicChanged?.Invoke(GetMicStatus()); } catch { }
    }

    public static ISampleProvider MatchFormat(ISampleProvider src, WaveFormat target)
    {
        int inCh = src.WaveFormat.Channels;
        int outCh = target.Channels;
        if (inCh == 1 && outCh == 2) src = new MonoToStereoSampleProvider(src);
        else if (inCh == 2 && outCh == 1) src = new StereoToMonoSampleProvider(src);
        else if (inCh != outCh) src = new ChannelMapSampleProvider(src, outCh);
        if (src.WaveFormat.SampleRate != target.SampleRate)
            src = new WdlResamplingSampleProvider(src, target.SampleRate);
        return src;
    }

    public static bool IsVirtualCable(string? name)
    {
        if (string.IsNullOrWhiteSpace(name)) return false;
        string n = name.ToLowerInvariant();
        return n.Contains("cable input") || n.Contains("cable output") ||
               n.Contains("vb-audio") || n.Contains("cable-a") || n.Contains("cable-b") ||
               n.Contains("hi-fi cable") || n.Contains("voicemeeter") ||
               n.Contains("virtual audio cable") || n.Contains("virtual cable");
    }

    static int CablePriority(string? name)
    {
        if (string.IsNullOrWhiteSpace(name)) return 99;
        string n = name.ToLowerInvariant();
        if (n.Contains("cable input") && n.Contains("vb-audio")) return 0;
        if (n.Contains("cable input")) return 1;
        if (n.Contains("hi-fi cable input")) return 2;
        if (n.Contains("voicemeeter input") && !n.Contains("aux")) return 3;
        if (n.Contains("voicemeeter aux input")) return 4;
        if (n.Contains("voicemeeter")) return 5;
        if (n.Contains("virtual audio cable") || n.Contains("virtual cable")) return 6;
        if (n.Contains("vb-audio")) return 7;
        return 99;
    }

    static bool IsLoopbackLikeMic(string? name)
    {
        if (string.IsNullOrWhiteSpace(name)) return false;
        string n = name.ToLowerInvariant();
        return n.Contains("stereo mix") || n.Contains("what u hear") || n.Contains("wave out mix");
    }

    static MMDevice? FindVirtualCableRender(MMDeviceEnumerator en)
    {
        MMDevice? best = null;
        int bestPri = 99;
        try
        {
            var devs = en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
            foreach (var d in devs)
            {
                string fn = "";
                try { fn = d.FriendlyName ?? ""; } catch { }
                int pri = CablePriority(fn);
                if (pri < bestPri)
                {
                    best?.Dispose();
                    best = d;
                    bestPri = pri;
                }
                else
                {
                    d.Dispose();
                }
            }
        }
        catch { }
        return best;
    }

    static MMDevice? FindRealPhysicalMic(MMDeviceEnumerator en)
    {
        // Utamakan mic default Communications / Multimedia selama BUKAN virtual cable (cegah feedback loop!)
        foreach (var role in new[] { Role.Communications, Role.Multimedia })
        {
            try
            {
                var d = en.GetDefaultAudioEndpoint(DataFlow.Capture, role);
                string fn = d.FriendlyName ?? "";
                if (!IsVirtualCable(fn) && !IsLoopbackLikeMic(fn)) return d;
                d.Dispose();
            }
            catch { }
        }
        try
        {
            var devs = en.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active);
            MMDevice? chosen = null;
            foreach (var d in devs)
            {
                string fn = "";
                try { fn = d.FriendlyName ?? ""; } catch { }
                if (chosen == null && !IsVirtualCable(fn) && !IsLoopbackLikeMic(fn))
                    chosen = d;
                else
                    d.Dispose();
            }
            return chosen;
        }
        catch { return null; }
    }

    public static void Init(Config config)
    {
        lock (MicGate)
        {
            cfg = config;
            if (!config.SoundMicInit)
            {
                config.SoundMicInit = true;
                try
                {
                    using var en = new MMDeviceEnumerator();
                    using var cable = FindVirtualCableRender(en);
                    if (cable != null) config.SoundMicEnabled = true;
                }
                catch { }
                config.Save();
            }
        }
        SyncMicBridge();
        EmitMicChanged();
    }

    public static SoundMicSnap GetMicStatus()
    {
        bool enabled, monitor, passthrough;
        lock (MicGate)
        {
            enabled = cfg?.SoundMicEnabled ?? false;
            monitor = cfg?.SoundMicMonitor ?? true;
            passthrough = cfg?.SoundMicPassthrough ?? true;
        }
        string cableName = "";
        string micName = "";
        try
        {
            using var en = new MMDeviceEnumerator();
            using var cable = FindVirtualCableRender(en);
            if (cable != null) cableName = cable.FriendlyName ?? "";
            using var mic = FindRealPhysicalMic(en);
            if (mic != null) micName = mic.FriendlyName ?? "";
        }
        catch { }
        bool installed = !string.IsNullOrEmpty(cableName);
        return new SoundMicSnap(installed, installed && enabled, monitor, passthrough, cableName, micName, Bridge.IsActive);
    }

    public static void UpdateMicSettings(bool? enabled = null, bool? monitor = null, bool? passthrough = null)
    {
        lock (MicGate)
        {
            if (cfg != null)
            {
                if (enabled.HasValue) cfg.SoundMicEnabled = enabled.Value;
                if (monitor.HasValue) cfg.SoundMicMonitor = monitor.Value;
                if (passthrough.HasValue) cfg.SoundMicPassthrough = passthrough.Value;
                cfg.SoundMicInit = true;
                cfg.Save();
            }
        }
        SyncMicBridge();
        EmitMicChanged();
    }

    public static SoundMicSnap RefreshDevices(bool autoEnableIfFound = false)
    {
        if (autoEnableIfFound)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                using var cable = FindVirtualCableRender(en);
                if (cable != null)
                {
                    lock (MicGate)
                    {
                        if (cfg != null && !cfg.SoundMicEnabled)
                        {
                            cfg.SoundMicEnabled = true;
                            cfg.SoundMicInit = true;
                            cfg.Save();
                        }
                    }
                }
            }
            catch { }
        }
        SyncMicBridge();
        var snap = GetMicStatus();
        try { MicChanged?.Invoke(snap); } catch { }
        return snap;
    }

    static void SyncMicBridge()
    {
        bool want;
        lock (MicGate)
        {
            want = cfg != null && cfg.SoundMicEnabled && cfg.SoundMicPassthrough;
        }
        if (!want)
        {
            Bridge.Stop();
            return;
        }
        try
        {
            using var en = new MMDeviceEnumerator();
            var cable = FindVirtualCableRender(en);
            if (cable == null)
            {
                Bridge.Stop();
                return;
            }
            var mic = FindRealPhysicalMic(en);
            if (mic == null)
            {
                cable.Dispose();
                Bridge.Stop();
                return;
            }
            // Jika sudah aktif pada pasangan perangkat yang persis sama, jangan restart
            if (Bridge.IsActive &&
                string.Equals(Bridge.ActiveCableName, cable.FriendlyName, StringComparison.OrdinalIgnoreCase) &&
                string.Equals(Bridge.ActiveMicName, mic.FriendlyName, StringComparison.OrdinalIgnoreCase))
            {
                mic.Dispose();
                cable.Dispose();
                return;
            }
            Bridge.Start(mic, cable); // kepemilikan mic & cable berpindah ke Bridge
        }
        catch
        {
            Bridge.Stop();
        }
    }

    public static void Shutdown()
    {
        StopAll();
        Bridge.Stop();
    }

    sealed class ClipHandle
    {
        readonly List<IWavePlayer> players = new();
        readonly List<IDisposable> resources = new();
        public int Remaining;
        int disposed;

        public int Count => players.Count;

        public void Add(IWavePlayer player, IDisposable reader, MMDevice? dev = null)
        {
            players.Add(player);
            resources.Add(reader);
            if (dev != null) resources.Add(dev);
        }

        public void AttachStopped(EventHandler<StoppedEventArgs> handler)
        {
            Remaining = players.Count;
            foreach (var p in players) p.PlaybackStopped += handler;
        }

        public void PlayAll()
        {
            foreach (var p in players) p.Play();
        }

        public void DisposeOnce()
        {
            if (Interlocked.Exchange(ref disposed, 1) != 0) return;
            foreach (var p in players)
            {
                try { p.Stop(); } catch { }
                try { p.Dispose(); } catch { }
            }
            foreach (var r in resources)
            {
                try { r.Dispose(); } catch { }
            }
        }
    }

    static (WaveStream Reader, ISampleProvider Provider, int DurMs) OpenClip(string path, float vol)
    {
        WaveStream reader;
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
            provider = new VolumeSampleProvider(provider) { Volume = vol };
        return (reader, provider, durMs);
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

    public static (bool Ok, string? Err) Play(string? idOrPath, int volumePct = 100, string? label = null)
    {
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

        bool wantMic, wantMonitor;
        lock (MicGate)
        {
            wantMic = cfg?.SoundMicEnabled ?? false;
            wantMonitor = cfg?.SoundMicMonitor ?? true;
        }

        var handle = new ClipHandle();
        int durMs = 0;
        bool cableAdded = false;
        string cableId = "";
        try
        {
            // 1. Jalur Virtual Audio Cable (masuk ke Mic Discord / Game / Call)
            if (wantMic)
            {
                MMDevice? cableDev = null;
                try
                {
                    using var en = new MMDeviceEnumerator();
                    cableDev = FindVirtualCableRender(en);
                    if (cableDev != null)
                    {
                        cableId = cableDev.ID ?? "";
                        var (r, sp, d) = OpenClip(path, vol);
                        durMs = d;
                        WasapiOut? wasapi = null;
                        try
                        {
                            var mixFmt = cableDev.AudioClient.MixFormat;
                            wasapi = new WasapiOut(cableDev, AudioClientShareMode.Shared, true, 40);
                            wasapi.Init(MatchFormat(sp, mixFmt).ToWaveProvider());
                            handle.Add(wasapi, r, cableDev);
                            wasapi = null;
                            cableDev = null; // kepemilikan pindah ke handle
                            cableAdded = true;
                        }
                        catch
                        {
                            try { wasapi?.Dispose(); } catch { }
                            try { r.Dispose(); } catch { }
                            throw;
                        }
                    }
                }
                catch
                {
                    try { cableDev?.Dispose(); } catch { }
                    cableId = "";
                }
            }

            // 2. Jalur Monitor lokal (Speaker / Headset PC default — hindari duplikasi bila speaker default = VB-Cable!)
            bool needMonitor = !cableAdded || wantMonitor;
            if (needMonitor && cableAdded && !string.IsNullOrEmpty(cableId))
            {
                try
                {
                    using var en = new MMDeviceEnumerator();
                    using var defOut = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    if (string.Equals(defOut.ID, cableId, StringComparison.OrdinalIgnoreCase))
                        needMonitor = false;
                }
                catch { }
            }

            if (needMonitor)
            {
                var (r, sp, d) = OpenClip(path, vol);
                if (durMs == 0) durMs = d;
                try
                {
                    var waveOut = new WaveOutEvent { DesiredLatency = 80 };
                    waveOut.Init(sp);
                    handle.Add(waveOut, r);
                }
                catch
                {
                    try { r.Dispose(); } catch { }
                    if (!cableAdded) throw;
                }
            }

            if (handle.Count == 0)
                throw new InvalidOperationException("Tidak ada perangkat audio aktif");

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

            void OnPlayerStopped(object? _, StoppedEventArgs __)
            {
                if (Interlocked.Decrement(ref handle.Remaining) > 0) return;
                bool wasCurrent = false;
                lock (Gate)
                {
                    if (ReferenceEquals(current, handle))
                    {
                        current = null;
                        wasCurrent = true;
                    }
                }
                if (wasCurrent) EmitState(false, "", "", 0);
                _ = Task.Run(handle.DisposeOnce);
            }

            // Daftarkan event sebelum PlayAll agar tidak terlewat pada klip sangat singkat
            handle.AttachStopped(OnPlayerStopped);
            handle.PlayAll();
            EmitState(true, cid, clipName, durMs);
            return (true, null);
        }
        catch (Exception ex)
        {
            handle.DisposeOnce();
            EmitState(false, "", "", 0);
            return (false, "Gagal memutar suara: " + ex.Message);
        }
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
