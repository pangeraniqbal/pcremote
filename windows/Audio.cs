using System.Buffers.Binary;
using System.Diagnostics;
using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;
using NAudio.Wave;

namespace PCRemote;

record AudioSnap(int Vol, bool Muted, string Mic);
record MixerItem(int Pid, string Name, int Vol, bool Muted);
record AudioOutputItem(string Id, string Name, bool Active);

[ComImport, Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9")]
class PolicyConfigClient { }

[ComImport, Guid("f8679f50-850a-41cf-9c72-430f290290c8"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IPolicyConfig
{
    [PreserveSig] int GetMixFormat([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr fmt);
    [PreserveSig] int GetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id, int def, IntPtr fmt);
    [PreserveSig] int ResetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id);
    [PreserveSig] int SetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr eFmt, IntPtr mFmt);
    [PreserveSig] int GetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string id, int def, IntPtr p1, IntPtr p2);
    [PreserveSig] int SetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr p);
    [PreserveSig] int GetShareMode([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr mode);
    [PreserveSig] int SetShareMode([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr mode);
    [PreserveSig] int GetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string id, int bFx, IntPtr key, IntPtr pv);
    [PreserveSig] int SetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string id, int bFx, IntPtr key, IntPtr pv);
    [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string id, int role);
    [PreserveSig] int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string id, int vis);
}

[ComImport, Guid("568b9108-44bf-40b4-9006-86afe5b5a620"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
interface IPolicyConfigVista
{
    [PreserveSig] int GetMixFormat([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr fmt);
    [PreserveSig] int GetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id, int def, IntPtr fmt);
    [PreserveSig] int SetDeviceFormat([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr eFmt, IntPtr mFmt);
    [PreserveSig] int GetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string id, int def, IntPtr p1, IntPtr p2);
    [PreserveSig] int SetProcessingPeriod([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr p);
    [PreserveSig] int GetShareMode([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr mode);
    [PreserveSig] int SetShareMode([MarshalAs(UnmanagedType.LPWStr)] string id, IntPtr mode);
    [PreserveSig] int GetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string id, int bFx, IntPtr key, IntPtr pv);
    [PreserveSig] int SetPropertyValue([MarshalAs(UnmanagedType.LPWStr)] string id, int bFx, IntPtr key, IntPtr pv);
    [PreserveSig] int SetDefaultEndpoint([MarshalAs(UnmanagedType.LPWStr)] string id, int role);
    [PreserveSig] int SetEndpointVisibility([MarshalAs(UnmanagedType.LPWStr)] string id, int vis);
}

/// <summary>
/// Volume master, mute mic semua perangkat, dan mixer per-aplikasi (Core Audio / WASAPI).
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
        var res = new Dictionary<string, (MixerItem Item, bool Active)>(StringComparer.OrdinalIgnoreCase);
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                using var d = Render(en);
                if (d == null) return new List<MixerItem>();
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
                        if (res.TryGetValue(name, out var prev) && (prev.Active || !isAct)) continue;
                        var sv = s.SimpleAudioVolume;
                        res[name] = (new MixerItem((int)pid, name, (int)Math.Round(sv.Volume * 100), sv.Mute), isAct);
                    }
                    catch { }
                }
            }
            catch { }
        }
        return res.Values.Select(x => x.Item).OrderBy(x => x.Name, StringComparer.OrdinalIgnoreCase).ToList();
    }

    public static void SetApp(int pid, int? vol, bool? mute)
    {
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                using var d = Render(en);
                if (d == null) return;
                string targetName = ProcName(pid);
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
        }
    }

    // ---- Perangkat output audio (Speaker / Headset Bluetooth / Monitor) ----
    public static List<AudioOutputItem> Outputs()
    {
        var list = new List<AudioOutputItem>();
        lock (Gate)
        {
            try
            {
                using var en = new MMDeviceEnumerator();
                string defId = "";
                using (var def = Render(en))
                {
                    if (def != null) defId = def.ID ?? "";
                }
                var devs = en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
                foreach (var d in devs)
                {
                    try
                    {
                        string id = d.ID ?? "";
                        string name = d.FriendlyName ?? "";
                        if (!string.IsNullOrWhiteSpace(id) && !string.IsNullOrWhiteSpace(name))
                            list.Add(new AudioOutputItem(id, name, string.Equals(id, defId, StringComparison.OrdinalIgnoreCase)));
                    }
                    catch { }
                    finally { d.Dispose(); }
                }
            }
            catch { }
        }
        return list.OrderBy(x => x.Name, StringComparer.OrdinalIgnoreCase).ToList();
    }

    public static bool SetOutput(string id)
    {
        if (string.IsNullOrWhiteSpace(id)) return false;
        lock (Gate)
        {
            object? obj = null;
            try
            {
                obj = new PolicyConfigClient();
                if (obj is IPolicyConfig pc)
                {
                    pc.SetDefaultEndpoint(id, 0);
                    pc.SetDefaultEndpoint(id, 1);
                    pc.SetDefaultEndpoint(id, 2);
                    return true;
                }
                if (obj is IPolicyConfigVista pv)
                {
                    pv.SetDefaultEndpoint(id, 0);
                    pv.SetDefaultEndpoint(id, 1);
                    pv.SetDefaultEndpoint(id, 2);
                    return true;
                }
                return false;
            }
            catch { return false; }
            finally
            {
                if (obj != null && Marshal.IsComObject(obj)) Marshal.ReleaseComObject(obj);
            }
        }
    }
}

/// <summary>WASAPI Loopback capture berlatensi sangat rendah (~12 ms buffer, wake setiap 6 ms).</summary>
sealed class LowLatencyLoopbackCapture : WasapiCapture
{
    public LowLatencyLoopbackCapture(MMDevice device, int bufferMs = 12)
        : base(device, false, bufferMs) { }

    protected override AudioClientStreamFlags GetAudioClientStreamFlags() => AudioClientStreamFlags.Loopback;
}

/// <summary>
/// Menangkap audio sistem Windows secara real-time via WASAPI Loopback,
/// mengonversi ke 16-bit Stereo PCM (48 kHz / 44.1 kHz) tanpa resampling bila sudah cocok,
/// lalu memecahnya menjadi paket 5 ms (&lt; 1000 byte) agar latensi seminimal mungkin &amp; tanpa fragmentasi UDP.
/// </summary>
sealed class AudioStreamer : IDisposable
{
    static readonly Guid SubtypeIeeeFloat = new("00000003-0000-0010-8000-00aa00389b71");

    readonly object gate = new();
    Action<byte[], int, int>? onPacket;
    LowLatencyLoopbackCapture? cap;
    MMDevice? dev;
    volatile bool wantRun;
    bool timerRaised;
    int gen;

    // State packetizer (hanya diakses dari callback CaptureThread NAudio)
    byte[] pktBuf = new byte[960];
    int pktPos;
    int pktBytes = 960;
    int outRate = 48000;
    int silentRun;
    bool pktHasAudio;
    double rsPhase;
    float prevL, prevR;

    public bool IsRunning => wantRun;

    public void Start(Action<byte[], int, int> packetCallback)
    {
        int myGen;
        lock (gate)
        {
            onPacket = packetCallback;
            if (wantRun && cap != null) return;
            wantRun = true;
            myGen = ++gen;
            if (!timerRaised)
            {
                try { Native.timeBeginPeriod(1); timerRaised = true; } catch { }
            }
        }
        StartInternal(myGen);
    }

    public void Stop()
    {
        lock (gate)
        {
            wantRun = false;
            gen++;
            StopInternalLocked();
            if (timerRaised)
            {
                try { Native.timeEndPeriod(1); } catch { }
                timerRaised = false;
            }
        }
    }

    public void RestartIfRunning()
    {
        int myGen;
        lock (gate)
        {
            if (!wantRun) return;
            myGen = ++gen;
            StopInternalLocked();
        }
        _ = Task.Run(async () =>
        {
            await Task.Delay(250);
            StartInternal(myGen);
        });
    }

    void StopInternalLocked()
    {
        var c = cap; cap = null;
        var d = dev; dev = null;
        if (c != null)
        {
            try { c.StopRecording(); } catch { }
            try { c.Dispose(); } catch { }
        }
        if (d != null)
        {
            try { d.Dispose(); } catch { }
        }
    }

    void StartInternal(int expectedGen)
    {
        lock (gate)
        {
            if (!wantRun || gen != expectedGen) return;
            StopInternalLocked();
            try
            {
                using var en = new MMDeviceEnumerator();
                var d = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                var c = new LowLatencyLoopbackCapture(d, 12);
                var fmt = c.WaveFormat;

                outRate = fmt.SampleRate == 44100 ? 44100 : 48000;
                int pktFrames = outRate == 44100 ? 220 : 240; // ~5.0 ms per paket
                pktBytes = pktFrames * 4;
                if (pktBuf.Length < pktBytes) pktBuf = new byte[pktBytes];
                pktPos = 0;
                silentRun = 0;
                pktHasAudio = false;
                rsPhase = 0;
                prevL = 0; prevR = 0;

                bool isFloat = fmt.Encoding == WaveFormatEncoding.IeeeFloat ||
                    (fmt is WaveFormatExtensible ext && ext.SubFormat == SubtypeIeeeFloat);
                int bits = fmt.BitsPerSample;
                int ch = Math.Max(1, fmt.Channels);
                int inRate = Math.Max(8000, fmt.SampleRate);

                c.DataAvailable += (_, e) => OnData(e.Buffer, e.BytesRecorded, inRate, ch, bits, isFloat);
                c.RecordingStopped += (_, _) =>
                {
                    bool retry;
                    int nextGen;
                    lock (gate)
                    {
                        retry = wantRun && gen == expectedGen;
                        nextGen = retry ? ++gen : gen;
                    }
                    if (retry)
                    {
                        _ = Task.Run(async () =>
                        {
                            await Task.Delay(400);
                            StartInternal(nextGen);
                        });
                    }
                };

                dev = d;
                cap = c;
                c.StartRecording();
            }
            catch
            {
                StopInternalLocked();
            }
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

    void EmitStereo(float l, float r)
    {
        short sl = (short)Math.Clamp((int)MathF.Round(l * 32767f), short.MinValue, short.MaxValue);
        short sr = (short)Math.Clamp((int)MathF.Round(r * 32767f), short.MinValue, short.MaxValue);
        if (sl != 0 || sr != 0) pktHasAudio = true;

        pktBuf[pktPos++] = (byte)(sl & 0xFF);
        pktBuf[pktPos++] = (byte)((sl >> 8) & 0xFF);
        pktBuf[pktPos++] = (byte)(sr & 0xFF);
        pktBuf[pktPos++] = (byte)((sr >> 8) & 0xFF);

        if (pktPos >= pktBytes)
        {
            if (pktHasAudio)
            {
                silentRun = 0;
                onPacket?.Invoke(pktBuf, pktBytes, outRate);
            }
            else if (silentRun < 24) // kirim ~120 ms tail hening agar transisi ke diam bebas bunyi klik
            {
                silentRun++;
                onPacket?.Invoke(pktBuf, pktBytes, outRate);
            }
            pktPos = 0;
            pktHasAudio = false;
        }
    }

    void OnData(byte[] buf, int recorded, int inRate, int ch, int bits, bool isFloat)
    {
        if (!wantRun || recorded <= 0) return;
        int bps = bits / 8;
        int frameBytes = bps * ch;
        if (frameBytes <= 0) return;
        int frames = recorded / frameBytes;
        if (frames <= 0) return;

        if (inRate == outRate)
        {
            for (int i = 0; i < frames; i++)
            {
                int o = i * frameBytes;
                ReadStereo(buf, o, ch, bps, bits, isFloat, out float l, out float r);
                EmitStereo(l, r);
            }
        }
        else
        {
            double step = (double)inRate / outRate;
            double pos = rsPhase;
            while (pos < frames)
            {
                int idx = (int)pos;
                float frac = (float)(pos - idx);
                float l0, r0, l1, r1;
                if (idx == 0)
                {
                    l0 = prevL; r0 = prevR;
                    ReadStereo(buf, 0, ch, bps, bits, isFloat, out l1, out r1);
                }
                else
                {
                    ReadStereo(buf, (idx - 1) * frameBytes, ch, bps, bits, isFloat, out l0, out r0);
                    ReadStereo(buf, idx * frameBytes, ch, bps, bits, isFloat, out l1, out r1);
                }
                EmitStereo(l0 + (l1 - l0) * frac, r0 + (r1 - r0) * frac);
                pos += step;
            }
            rsPhase = pos - frames;
            ReadStereo(buf, (frames - 1) * frameBytes, ch, bps, bits, isFloat, out prevL, out prevR);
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
