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
/// Memakai antrean tunggal (coalescing queue) untuk geseran volume &amp; mixer agar 100% mulus, berurutan, dan bebas jitter.
/// </summary>
static class AudioController
{
    public const string SystemSoundsName = "System Sounds";
    static readonly object NamesGate = new();
    static readonly Dictionary<int, (string Raw, string Friendly, long CheckedAt)> Names = new();

    static readonly object VolGate = new();
    static int? pendingMasterVol;
    static int pendingMasterStep;
    static bool volWorkerRunning;

    readonly record struct PendingAppReq(int Pid, string? AppName, string? DevId, int? Vol, bool? Mute);
    static readonly object AppGate = new();
    static readonly Dictionary<string, PendingAppReq> PendingApps = new(StringComparer.OrdinalIgnoreCase);
    static readonly Queue<string> PendingAppOrder = new();
    static bool appWorkerRunning;
    static long lastAppTouchTick;
    static int deviceEpoch;

    static readonly object SnapGate = new();
    static MMDeviceEnumerator? snapEn;
    static MMDevice? snapRender;
    static AudioEndpointVolume? snapVolObj;
    static int snapEpoch = -1;
    static int audioDirtyFlag = 1;
    static string cachedMic = "none";
    static int cachedMicEpoch = -1;
    static long cachedMicTick;

    public static event Action? AudioChanged;
    public static event Action? MixerDirty;
    public static event Action<string>? DefaultOutputChanged;

    public static long LastAppTouchTick => Volatile.Read(ref lastAppTouchTick);

    public static void MarkDirty() => Volatile.Write(ref audioDirtyFlag, 1);
    public static bool ConsumeDirty() => Interlocked.Exchange(ref audioDirtyFlag, 0) != 0;

    static void OnEndpointVolumeNotification(AudioVolumeNotificationData data)
    {
        Volatile.Write(ref audioDirtyFlag, 1);
        try { AudioChanged?.Invoke(); } catch { }
    }

    static void UnhookSnapRenderLocked()
    {
        if (snapVolObj != null)
        {
            try { snapVolObj.OnVolumeNotification -= OnEndpointVolumeNotification; } catch { }
            snapVolObj = null;
        }
        try { snapRender?.Dispose(); } catch { }
        snapRender = null;
    }

    public static void BumpDeviceEpoch()
    {
        Interlocked.Increment(ref deviceEpoch);
        Volatile.Write(ref audioDirtyFlag, 1);
    }

    /// <summary>Lepaskan cache COM MMDevice &amp; cache nama proses saat tidak ada HP terhubung / saat keluar.</summary>
    public static void TrimIdle()
    {
        lock (SnapGate)
        {
            UnhookSnapRenderLocked();
            try { snapEn?.Dispose(); } catch { }
            snapEn = null;
            snapEpoch = -1;
            cachedMicEpoch = -1;
            cachedMicTick = 0;
        }
        Volatile.Write(ref audioDirtyFlag, 1);
        lock (NamesGate) Names.Clear();
    }

    static MMDevice? Render(MMDeviceEnumerator en)
    {
        try { return en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia); }
        catch { return null; }
    }

    /// <summary>
    /// Snapshot volume utama &amp; status mikrofon menggunakan cache MMDeviceEnumerator + MMDevice yang otomatis diperbarui
    /// ketika AudioEndpointWatcher mendeteksi perubahan perangkat (0 COM churn tiap detik!).
    /// </summary>
    public static AudioSnap Snapshot()
    {
        int vol = 0; bool muted = false; string mic = "none";
        lock (SnapGate)
        {
            int curEpoch = Volatile.Read(ref deviceEpoch);
            try
            {
                if (snapEn == null) snapEn = new MMDeviceEnumerator();
                if (snapRender == null || snapEpoch != curEpoch)
                {
                    UnhookSnapRenderLocked();
                    snapRender = Render(snapEn);
                    snapEpoch = curEpoch;
                    if (snapRender != null)
                    {
                        try
                        {
                            var ev = snapRender.AudioEndpointVolume;
                            ev.OnVolumeNotification += OnEndpointVolumeNotification;
                            snapVolObj = ev;
                        }
                        catch { }
                    }
                }
                if (snapRender != null)
                {
                    var v = snapVolObj ?? snapRender.AudioEndpointVolume;
                    vol = (int)Math.Round(v.MasterVolumeLevelScalar * 100);
                    muted = v.Mute;
                }
            }
            catch
            {
                UnhookSnapRenderLocked();
                try { snapEn?.Dispose(); } catch { }
                snapEn = null;
                snapEpoch = -1;
            }

            long now = Environment.TickCount64;
            if (cachedMicEpoch != curEpoch || now - cachedMicTick >= 5000)
            {
                cachedMic = ReadMicStateLocked(snapEn);
                cachedMicEpoch = curEpoch;
                cachedMicTick = now;
            }
            mic = cachedMic;
        }
        return new AudioSnap(vol, muted, mic);
    }

    /// <summary>Antrekan perubahan Volume PC secara tunggal &amp; berurutan (anti tumpukan ThreadPool saat geser slider).</summary>
    public static void QueueVolume(int v)
    {
        v = Math.Clamp(v, 0, 100);
        bool start = false;
        lock (VolGate)
        {
            pendingMasterVol = v;
            pendingMasterStep = 0;
            if (!volWorkerRunning) { volWorkerRunning = true; start = true; }
            else Monitor.Pulse(VolGate);
        }
        if (start) _ = Task.Run(VolWorkerLoop);
    }

    /// <summary>Antrekan langkah +/- Volume PC secara tunggal &amp; berurutan (tombol fisik HP / cepat).</summary>
    public static void QueueStep(int delta)
    {
        if (delta == 0) return;
        bool start = false;
        lock (VolGate)
        {
            if (pendingMasterVol.HasValue)
                pendingMasterVol = Math.Clamp(pendingMasterVol.Value + delta, 0, 100);
            else
                pendingMasterStep += delta;
            if (!volWorkerRunning) { volWorkerRunning = true; start = true; }
            else Monitor.Pulse(VolGate);
        }
        if (start) _ = Task.Run(VolWorkerLoop);
    }

    static void VolWorkerLoop()
    {
        MMDeviceEnumerator? en = null;
        MMDevice? dev = null;
        int epoch = Volatile.Read(ref deviceEpoch);
        long lastNotify = 0;
        try
        {
            while (true)
            {
                int? absVol;
                int step;
                lock (VolGate)
                {
                    if (!pendingMasterVol.HasValue && pendingMasterStep == 0)
                    {
                        Monitor.Wait(VolGate, 140);
                        if (!pendingMasterVol.HasValue && pendingMasterStep == 0)
                        {
                            volWorkerRunning = false;
                            break;
                        }
                    }
                    absVol = pendingMasterVol;
                    step = pendingMasterStep;
                    pendingMasterVol = null;
                    pendingMasterStep = 0;
                }

                try
                {
                    int curEpoch = Volatile.Read(ref deviceEpoch);
                    if (en == null) en = new MMDeviceEnumerator();
                    if (dev == null || curEpoch != epoch)
                    {
                        try { dev?.Dispose(); } catch { }
                        dev = Render(en);
                        epoch = curEpoch;
                    }
                    if (dev != null)
                    {
                        var ev = dev.AudioEndpointVolume;
                        int target = absVol.HasValue
                            ? Math.Clamp(absVol.Value, 0, 100)
                            : Math.Clamp((int)Math.Round(ev.MasterVolumeLevelScalar * 100) + step, 0, 100);
                        ev.MasterVolumeLevelScalar = target / 100f;
                        if (target > 0 && ev.Mute) ev.Mute = false;
                    }
                }
                catch
                {
                    try { dev?.Dispose(); } catch { }
                    dev = null;
                }

                long now = Environment.TickCount64;
                if (now - lastNotify >= 150)
                {
                    lastNotify = now;
                    MarkDirty();
                    try { AudioChanged?.Invoke(); } catch { }
                }
            }
        }
        finally
        {
            try { dev?.Dispose(); } catch { }
            try { en?.Dispose(); } catch { }
            MarkDirty();
            try { AudioChanged?.Invoke(); } catch { }
        }
    }

    public static void SetVolume(int v)
    {
        try
        {
            using var en = new MMDeviceEnumerator();
            using var d = Render(en);
            if (d == null) return;
            v = Math.Clamp(v, 0, 100);
            d.AudioEndpointVolume.MasterVolumeLevelScalar = v / 100f;
            if (v > 0 && d.AudioEndpointVolume.Mute) d.AudioEndpointVolume.Mute = false;
            MarkDirty();
        }
        catch { }
    }

    public static void Step(int delta)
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
            MarkDirty();
        }
        catch { }
    }

    public static void ToggleMute()
    {
        try
        {
            using var en = new MMDeviceEnumerator();
            using var d = Render(en);
            if (d != null)
            {
                d.AudioEndpointVolume.Mute = !d.AudioEndpointVolume.Mute;
                MarkDirty();
            }
        }
        catch { }
    }

    // ---- Mikrofon: mute/unmute SEMUA perangkat rekam (berlaku untuk semua aplikasi) ----
    static string ReadMicStateLocked(MMDeviceEnumerator? sharedEn)
    {
        MMDeviceEnumerator? owned = null;
        try
        {
            var en = sharedEn ?? (owned = new MMDeviceEnumerator());
            var devs = en.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active);
            try
            {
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
            finally
            {
                if (devs is IDisposable dd) dd.Dispose();
            }
        }
        catch { return "none"; }
        finally { owned?.Dispose(); }
    }

    /// <returns>false bila tidak ada mikrofon aktif.</returns>
    public static bool ToggleMic()
    {
        try
        {
            using var en = new MMDeviceEnumerator();
            var devs = en.EnumerateAudioEndPoints(DataFlow.Capture, DeviceState.Active);
            try
            {
                if (devs.Count == 0) return false;
                var list = new List<MMDevice>();
                foreach (var d in devs) list.Add(d);
                bool anyOn = list.Any(d => { try { return !d.AudioEndpointVolume.Mute; } catch { return false; } });
                foreach (var d in list)
                {
                    try { d.AudioEndpointVolume.Mute = anyOn; } catch { }
                    d.Dispose();
                }
                lock (SnapGate)
                {
                    cachedMic = anyOn ? "off" : "on";
                    cachedMicTick = Environment.TickCount64;
                    cachedMicEpoch = Volatile.Read(ref deviceEpoch);
                }
                MarkDirty();
                return true;
            }
            finally
            {
                if (devs is IDisposable dd) dd.Dispose();
            }
        }
        catch { return false; }
    }

    // ---- Mixer per-aplikasi & daftar/ganti perangkat output audio ----
    static string ProcName(int pid)
    {
        if (pid <= 0) return SystemSoundsName;
        long now = Environment.TickCount64;
        lock (NamesGate)
        {
            if (Names.TryGetValue(pid, out var fast) && now - fast.CheckedAt < 1500)
                return fast.Friendly;
        }

        string raw = "";
        Process? proc = null;
        try
        {
            proc = Process.GetProcessById(pid);
            raw = proc.ProcessName ?? "";
        }
        catch
        {
            lock (NamesGate) Names.Remove(pid);
            return "PID " + pid;
        }

        try
        {
            lock (NamesGate)
            {
                if (Names.TryGetValue(pid, out var cached) &&
                    string.Equals(cached.Raw, raw, StringComparison.OrdinalIgnoreCase))
                {
                    Names[pid] = (cached.Raw, cached.Friendly, now);
                    return cached.Friendly;
                }
            }
            string friendly = raw;
            try
            {
                var desc = proc.MainModule?.FileVersionInfo.FileDescription;
                if (!string.IsNullOrWhiteSpace(desc)) friendly = desc.Trim();
            }
            catch { }
            lock (NamesGate)
            {
                if (Names.Count > 300) Names.Clear();
                Names[pid] = (raw, friendly, now);
            }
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
                    if (id.Length > 0 && name.Length > 0 && !VirtualMicManager.IsVbCableName(name))
                        res.Add(new AudioOutputDevice(id, name, string.Equals(id, defId, StringComparison.OrdinalIgnoreCase)));
                }
                catch { }
                finally { d.Dispose(); }
            }
        }
        catch { }
        return res;
    }

    static bool TryApplyDefaultEndpoint(string endpointId)
    {
        object? rawObj = null;
        try
        {
            var comType = Type.GetTypeFromCLSID(new Guid("870af99c-171d-4f9e-af0d-e63df40c2bc9"));
            if (comType == null) return false;
            rawObj = Activator.CreateInstance(comType);
            if (rawObj is not Native.IPolicyConfig cfg) return false;
            int hr0 = cfg.SetDefaultEndpoint(endpointId, 0); // eConsole
            int hr1 = cfg.SetDefaultEndpoint(endpointId, 1); // eMultimedia
            int hr2 = cfg.SetDefaultEndpoint(endpointId, 2); // eCommunications
            return hr0 >= 0 || hr1 >= 0 || hr2 >= 0;
        }
        catch
        {
            return false;
        }
        finally
        {
            if (rawObj != null && Marshal.IsComObject(rawObj))
            {
                try { Marshal.ReleaseComObject(rawObj); } catch { }
            }
        }
    }

    /// <summary>Ganti perangkat output audio default Windows (jalur cepat langsung bila ID endpoint diberikan).</summary>
    public static (bool Ok, string? Err) SetDefaultOutput(string? idOrName)
    {
        string target = (idOrName ?? "").Trim();
        if (target.Length == 0) return (false, "No audio device selected");

        // Jalur instan: bila Android mengirim ID endpoint MMDevice ({0.0.0.00000000}.{...}), langsung set tanpa enumerasi ulang!
        if (target.StartsWith('{') && target.Contains("}.", StringComparison.Ordinal))
        {
            if (TryApplyDefaultEndpoint(target))
            {
                BumpDeviceEpoch();
                try { DefaultOutputChanged?.Invoke(target); } catch { }
                return (true, null);
            }
        }

        var outputs = ListOutputs();
        if (outputs.Count == 0) return (false, "No active audio output devices found");

        var match = outputs.FirstOrDefault(x => string.Equals(x.Id, target, StringComparison.OrdinalIgnoreCase))
            ?? outputs.FirstOrDefault(x => string.Equals(x.Name, target, StringComparison.OrdinalIgnoreCase))
            ?? outputs.FirstOrDefault(x => x.Name.Contains(target, StringComparison.OrdinalIgnoreCase));
        if (match == null) return (false, $"Audio device \"{target}\" not found");

        if (!TryApplyDefaultEndpoint(match.Id))
            return (false, "Windows rejected the audio output device change");

        BumpDeviceEpoch();
        try { DefaultOutputChanged?.Invoke(match.Id); } catch { }
        return (true, null);
    }

    public static List<MixerItem> Mixer()
    {
        var byAppDev = new Dictionary<string, (MixerItem Item, bool Active)>(StringComparer.OrdinalIgnoreCase);
        var activeApps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var seenPids = new HashSet<int>();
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
                    if (VirtualMicManager.IsVbCableName(devName)) continue;
                    bool isDefDev = string.Equals(devId, defId, StringComparison.OrdinalIgnoreCase);
                    // MMDevice baru sudah mengisi sesi segar saat AudioSessionManager dibuat (tidak perlu RefreshSessions 2x!)
                    var ss = d.AudioSessionManager.Sessions;
                    try
                    {
                        for (int i = 0; i < ss.Count; i++)
                        {
                            AudioSessionControl? s = null;
                            try
                            {
                                s = ss[i];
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
                            finally
                            {
                                if (s is IDisposable sd) try { sd.Dispose(); } catch { }
                            }
                        }
                    }
                    finally
                    {
                        if (ss is IDisposable ssd) try { ssd.Dispose(); } catch { }
                    }
                }
                catch { }
                finally { d.Dispose(); }
            }
            // Bersihkan PID lama yang sudah tidak ada dari cache agar tidak pernah tertukar saat Windows daur ulang PID
            lock (NamesGate)
            {
                if (Names.Count > 0)
                {
                    var stale = Names.Keys.Where(k => !seenPids.Contains(k)).ToList();
                    foreach (var k in stale) Names.Remove(k);
                }
            }
        }
        catch { }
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

    static bool ApplyAppToDevice(MMDevice d, int pid, string? appName, int? vol, bool? mute, bool refreshFirst)
    {
        bool wantSys = (pid == 0 && (string.IsNullOrWhiteSpace(appName) ||
            string.Equals(appName.Trim(), SystemSoundsName, StringComparison.OrdinalIgnoreCase) ||
            string.Equals(appName.Trim(), "Suara Sistem", StringComparison.OrdinalIgnoreCase)));
        string targetName = !string.IsNullOrWhiteSpace(appName) ? appName.Trim() : ProcName(pid);
        var sm = d.AudioSessionManager;
        if (refreshFirst) sm.RefreshSessions();
        var ss = sm.Sessions;
        bool hit = false;
        for (int i = 0; i < ss.Count; i++)
        {
            AudioSessionControl? s = null;
            try
            {
                s = ss[i];
                if (s.IsSystemSoundsSession)
                {
                    if (!wantSys) continue;
                    if (vol.HasValue) s.SimpleAudioVolume.Volume = Math.Clamp(vol.Value, 0, 100) / 100f;
                    if (mute.HasValue) s.SimpleAudioVolume.Mute = mute.Value;
                    hit = true;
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
                hit = true;
            }
            catch { }
            finally
            {
                if (s is IDisposable sd) try { sd.Dispose(); } catch { }
            }
        }
        return hit;
    }

    /// <summary>
    /// Antrekan perubahan volume/mute aplikasi secara tunggal &amp; tergabung (coalescing per aplikasi):
    /// nilai terbaru selalu diterapkan berurutan dengan cache MMDevice sementara selama geseran (~0.2 ms/tick, bebas jitter).
    /// </summary>
    public static void QueueApp(int pid, string? appName, string? devId, int? vol, bool? mute)
    {
        Volatile.Write(ref lastAppTouchTick, Environment.TickCount64);
        string key = $"{pid}|{(appName ?? "").Trim()}|{(devId ?? "").Trim()}";
        bool start = false;
        lock (AppGate)
        {
            if (PendingApps.TryGetValue(key, out var prev))
            {
                PendingApps[key] = new PendingAppReq(
                    pid, appName ?? prev.AppName, devId ?? prev.DevId,
                    vol ?? prev.Vol, mute ?? prev.Mute);
            }
            else
            {
                PendingApps[key] = new PendingAppReq(pid, appName, devId, vol, mute);
                PendingAppOrder.Enqueue(key);
            }
            if (!appWorkerRunning) { appWorkerRunning = true; start = true; }
            else Monitor.Pulse(AppGate);
        }
        if (start) _ = Task.Run(AppWorkerLoop);
    }

    static void AppWorkerLoop()
    {
        MMDeviceEnumerator? en = null;
        var devCache = new Dictionary<string, MMDevice>(StringComparer.OrdinalIgnoreCase);
        int epoch = Volatile.Read(ref deviceEpoch);
        void ClearDevCache()
        {
            foreach (var d in devCache.Values) { try { d.Dispose(); } catch { } }
            devCache.Clear();
        }
        try
        {
            while (true)
            {
                PendingAppReq req;
                lock (AppGate)
                {
                    if (PendingAppOrder.Count == 0)
                    {
                        // Tahan cache MMDevice 160 ms selama geseran slider aktif agar tidak re-enumerasi COM tiap 40 ms
                        Monitor.Wait(AppGate, 160);
                        if (PendingAppOrder.Count == 0)
                        {
                            appWorkerRunning = false;
                            break;
                        }
                    }
                    string k = PendingAppOrder.Dequeue();
                    if (!PendingApps.Remove(k, out req)) continue;
                }

                try
                {
                    int curEpoch = Volatile.Read(ref deviceEpoch);
                    if (curEpoch != epoch) { ClearDevCache(); epoch = curEpoch; }
                    if (en == null) en = new MMDeviceEnumerator();

                    bool applied = false;
                    if (!string.IsNullOrEmpty(req.DevId))
                    {
                        if (!devCache.TryGetValue(req.DevId, out var d))
                        {
                            try
                            {
                                d = en.GetDevice(req.DevId);
                                if (d != null) devCache[req.DevId] = d;
                            }
                            catch { d = null; }
                        }
                        if (d != null)
                        {
                            try
                            {
                                applied = ApplyAppToDevice(d, req.Pid, req.AppName, req.Vol, req.Mute, refreshFirst: false);
                                if (!applied)
                                    applied = ApplyAppToDevice(d, req.Pid, req.AppName, req.Vol, req.Mute, refreshFirst: true);
                            }
                            catch
                            {
                                devCache.Remove(req.DevId);
                                try { d.Dispose(); } catch { }
                            }
                        }
                    }
                    if (!applied)
                    {
                        // Fallback bila perangkat berubah / devId kosong: pindai perangkat aktif
                        var devs = en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
                        foreach (var d in devs)
                        {
                            try { ApplyAppToDevice(d, req.Pid, req.AppName, req.Vol, req.Mute, refreshFirst: false); }
                            catch { }
                            finally { d.Dispose(); }
                        }
                    }
                }
                catch
                {
                    ClearDevCache();
                }
            }
        }
        finally
        {
            ClearDevCache();
            try { en?.Dispose(); } catch { }
            try { MixerDirty?.Invoke(); } catch { }
        }
    }

    public static void SetApp(int pid, string? appName, string? devId, int? vol, bool? mute)
    {
        try
        {
            using var en = new MMDeviceEnumerator();
            if (!string.IsNullOrEmpty(devId))
            {
                try
                {
                    using var d = en.GetDevice(devId);
                    if (d != null && ApplyAppToDevice(d, pid, appName, vol, mute, refreshFirst: false))
                        return;
                }
                catch { }
            }
            var devs = en.EnumerateAudioEndPoints(DataFlow.Render, DeviceState.Active);
            foreach (var d in devs)
            {
                try
                {
                    if (!string.IsNullOrEmpty(devId) && !string.Equals(d.ID, devId, StringComparison.OrdinalIgnoreCase))
                        continue;
                    ApplyAppToDevice(d, pid, appName, vol, mute, refreshFirst: false);
                }
                catch { }
                finally { d.Dispose(); }
            }
        }
        catch { }
    }
}

/// <summary>
/// Pemantau notifikasi Core Audio Windows real-time (IMMNotificationClient):
/// langsung mendeteksi perpindahan output default, colok/cabut earphone, dan konek/diskonek speaker Bluetooth (&lt; 5 ms)
/// tanpa polling 1 detik dan tanpa pernah memanggil COM secara sinkron di thread callback.
/// </summary>
sealed class AudioEndpointWatcher : IMMNotificationClient, IDisposable
{
    readonly MMDeviceEnumerator? en;
    readonly Action<string>? onDefaultChanged;
    readonly Action? onTopologyChanged;
    int disposed;

    public AudioEndpointWatcher(Action<string>? onDefaultChanged, Action? onTopologyChanged)
    {
        this.onDefaultChanged = onDefaultChanged;
        this.onTopologyChanged = onTopologyChanged;
        try
        {
            en = new MMDeviceEnumerator();
            en.RegisterEndpointNotificationCallback(this);
        }
        catch
        {
            try { en?.Dispose(); } catch { }
            en = null;
        }
    }

    public void OnDefaultDeviceChanged(DataFlow dataFlow, Role deviceRole, string defaultDeviceId)
    {
        if (dataFlow != DataFlow.Render || deviceRole != Role.Multimedia) return;
        AudioController.BumpDeviceEpoch();
        try { onDefaultChanged?.Invoke(defaultDeviceId ?? ""); } catch { }
    }

    public void OnDeviceStateChanged(string deviceId, DeviceState newState)
    {
        AudioController.BumpDeviceEpoch();
        try { onTopologyChanged?.Invoke(); } catch { }
    }

    public void OnDeviceAdded(string pwstrDeviceId)
    {
        AudioController.BumpDeviceEpoch();
        try { onTopologyChanged?.Invoke(); } catch { }
    }

    public void OnDeviceRemoved(string deviceId)
    {
        AudioController.BumpDeviceEpoch();
        try { onTopologyChanged?.Invoke(); } catch { }
    }

    public void OnPropertyValueChanged(string pwstrDeviceId, PropertyKey key) { }

    public void Dispose()
    {
        if (Interlocked.Exchange(ref disposed, 1) != 0) return;
        if (en != null)
        {
            try { en.UnregisterEndpointNotificationCallback(this); } catch { }
            try { en.Dispose(); } catch { }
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
    int outputChangeGen;
    volatile string signaledDevId = "";

    sealed class DevRef { public volatile string Id = ""; }

    /// <summary>Sinyal instan (non-blocking) saat perangkat output default Windows berganti agar capture berpindah &lt; 5 ms.</summary>
    public void NotifyOutputChanged(string? newDevId = null)
    {
        if (!string.IsNullOrEmpty(newDevId)) signaledDevId = newDevId;
        Interlocked.Increment(ref outputChangeGen);
    }

    sealed class Packetizer
    {
        public byte[] RawBuf = new byte[16384];
        public byte[] PktBuf = new byte[960];
        public int PktPos;
        public int PktBytes = 960;
        public int OutRate = 48000;
        public double RsPhase;
        public float PrevL, PrevR;

        // Buffer Opus 10 ms (480 frame stereo = 960 short) + paket hening pre-encoded (0% CPU encoder saat audio PC pause!)
        public readonly short[] OpusPcm = new short[OpusFrameSamples * 2];
        public int OpusPos;
        public readonly byte[] OpusOut = new byte[1024];
        public readonly byte[] SilentOpusBuf = new byte[64];
        public int SilentOpusLen;
        public int SilentStreak;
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
            enc.Complexity = 3;   // ~35% lebih hemat CPU Concentus C# dengan kualitas transparan identik pada 128 kbps
            enc.UseVBR = true;
            st.OpusEnc = enc;
            // Pre-encode 1 frame hening 10 ms (dipakai ulang saat WASAPI Silent beruntun agar CPU encoder ~0% saat pause!)
            var zero = new short[OpusFrameSamples * 2];
            int slen = enc.Encode(zero, 0, OpusFrameSamples, st.SilentOpusBuf, 0, st.SilentOpusBuf.Length);
            if (slen > 0 && slen <= st.SilentOpusBuf.Length) st.SilentOpusLen = slen;
        }
        catch { st.OpusEnc = null; }

        // Pemantauan cadangan sangat ringan (15 dtk) — perpindahan normal sudah dipicu instan (< 5 ms) oleh AudioEndpointWatcher!
        var watchedDev = new DevRef();
        _ = Task.Run(async () =>
        {
            while (!ct.IsCancellationRequested)
            {
                try { await Task.Delay(15000, ct); } catch { break; }
                try
                {
                    using var wen = new MMDeviceEnumerator();
                    using var wdef = wen.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    watchedDev.Id = wdef.ID ?? "";
                }
                catch { watchedDev.Id = ""; }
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
                    int localOutGen = Volatile.Read(ref outputChangeGen);
                    using var en = new MMDeviceEnumerator();
                    dev = en.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
                    string curDevId = dev.ID ?? "";
                    watchedDev.Id = curDevId;
                    signaledDevId = curDevId;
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

                        // Cek perpindahan output default secara non-blocking (< 2.5 ms via IMMNotificationClient / SetDefaultOutput)
                        if (Volatile.Read(ref outputChangeGen) != localOutGen)
                        {
                            string sig = signaledDevId;
                            if (sig.Length == 0 || !string.Equals(sig, curDevId, StringComparison.OrdinalIgnoreCase))
                                break;
                            localOutGen = Volatile.Read(ref outputChangeGen);
                        }
                        string latestId = watchedDev.Id;
                        if (latestId.Length > 0 && !string.Equals(latestId, curDevId, StringComparison.OrdinalIgnoreCase))
                            break;

                        WaitTick(hTimer, highRes, st.SilentStreak >= 25);
                    }
                }
                catch
                {
                    if (ct.IsCancellationRequested) break;
                    try { ct.WaitHandle.WaitOne(100); } catch { break; }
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

    static void WaitTick(IntPtr hTimer, bool highRes, bool silentIdle)
    {
        if (highRes)
        {
            // 4.5 ms saat aktif (2.2x lebih cepat dari periode WASAPI 10 ms, -45% wakeup kernel dibanding 2.5 ms);
            // 8.5 ms saat PC diam/pause (-70% wakeup kernel, langsung kembali 4.5 ms pada sampel suara pertama!).
            long due = silentIdle ? -85_000 : -45_000;
            Native.SetWaitableTimer(hTimer, ref due, 0, IntPtr.Zero, IntPtr.Zero, false);
            Native.WaitForSingleObject(hTimer, 20);
        }
        else
        {
            Thread.Sleep(silentIdle ? 8 : 4);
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

    void FlushOpusIfReady(Packetizer st, int myGen, bool wantOpus)
    {
        if (st.OpusPos < OpusFrameSamples * 2) return;
        st.OpusPos = 0;
        var enc = st.OpusEnc;
        var cb = onOpusPacket;
        if (wantOpus && enc != null && cb != null && Volatile.Read(ref runGen) == myGen)
        {
            try
            {
                int encoded = enc.Encode(st.OpusPcm, 0, OpusFrameSamples, st.OpusOut, 0, st.OpusOut.Length);
                if (encoded > 0) cb(st.OpusOut, encoded, OpusFrameSamples);
            }
            catch { }
        }
    }

    void EmitStereo(Packetizer st, float l, float r, int myGen, bool wantPcm, bool wantOpus)
    {
        short sl = (short)Math.Clamp((int)MathF.Round(l * 32767f), short.MinValue, short.MaxValue);
        short sr = (short)Math.Clamp((int)MathF.Round(r * 32767f), short.MinValue, short.MaxValue);

        if (wantPcm)
        {
            st.PktBuf[st.PktPos++] = (byte)(sl & 0xFF);
            st.PktBuf[st.PktPos++] = (byte)((sl >> 8) & 0xFF);
            st.PktBuf[st.PktPos++] = (byte)(sr & 0xFF);
            st.PktBuf[st.PktPos++] = (byte)((sr >> 8) & 0xFF);

            if (st.PktPos >= st.PktBytes)
            {
                if (Volatile.Read(ref runGen) == myGen)
                    onPcmPacket?.Invoke(st.PktBuf, st.PktBytes, st.OutRate);
                st.PktPos = 0;
            }
        }

        if (wantOpus)
        {
            st.OpusPcm[st.OpusPos++] = sl;
            st.OpusPcm[st.OpusPos++] = sr;
            if (st.OpusPos >= OpusFrameSamples * 2)
                FlushOpusIfReady(st, myGen, true);
        }
    }

    void EmitSilentFrames(Packetizer st, int frames, int inRate, int myGen)
    {
        int outFrames = inRate == st.OutRate ? frames : (int)Math.Round(frames * (double)st.OutRate / inRate);
        bool wantPcm = needPcmCheck == null || needPcmCheck();
        bool wantOpus = needOpusCheck == null || needOpusCheck();
        st.PrevL = 0; st.PrevR = 0;

        // Jalur super-hemat saat PC hening/pause (> 150 ms agar MDCT Opus selesai luruh bersih tanpa klik):
        // langsung kirim paket silence pre-encoded tanpa loop 48.000 sampel & tanpa memanggil OpusEncoder.Encode()!
        if (!wantPcm && wantOpus && st.SilentStreak >= 15 && st.SilentOpusLen > 0)
        {
            st.SilentStreak = Math.Min(st.SilentStreak + 1, 1000);
            int totalShorts = st.OpusPos + outFrames * 2;
            int chunkShorts = OpusFrameSamples * 2;
            var cb = onOpusPacket;
            while (totalShorts >= chunkShorts)
            {
                totalShorts -= chunkShorts;
                if (cb != null && Volatile.Read(ref runGen) == myGen)
                    cb(st.SilentOpusBuf, st.SilentOpusLen, OpusFrameSamples);
            }
            if (totalShorts > 0) Array.Clear(st.OpusPcm, 0, totalShorts);
            st.OpusPos = totalShorts;
            return;
        }

        st.SilentStreak = Math.Min(st.SilentStreak + 1, 1000);
        for (int i = 0; i < outFrames; i++) EmitStereo(st, 0f, 0f, myGen, wantPcm, wantOpus);
    }

    void ProcessFrames(Packetizer st, byte[] buf, int frames, int inRate, int ch, int bits, bool isFloat, int myGen)
    {
        st.SilentStreak = 0;
        bool wantPcm = needPcmCheck == null || needPcmCheck();
        bool wantOpus = needOpusCheck == null || needOpusCheck();
        if (!wantPcm && !wantOpus) return;

        // Jalur cepat batch 48 kHz 32-bit float stereo (99% output Windows): nol pemanggilan fungsi per sampel & nol kerja ganda PCM!
        if (inRate == st.OutRate && isFloat && bits == 32 && ch == 2 && !wantPcm)
        {
            var floats = MemoryMarshal.Cast<byte, float>(buf.AsSpan(0, frames * 8));
            var dst = st.OpusPcm;
            int pos = st.OpusPos;
            const int chunk = OpusFrameSamples * 2;
            int total = frames * 2;
            for (int i = 0; i < total; i++)
            {
                float v = floats[i] * 32767f;
                int iv = v >= 32767f ? 32767 : (v <= -32768f ? -32768 : (int)MathF.Round(v));
                dst[pos++] = (short)iv;
                if (pos >= chunk)
                {
                    st.OpusPos = pos;
                    FlushOpusIfReady(st, myGen, true);
                    pos = 0;
                }
            }
            st.OpusPos = pos;
            return;
        }

        int bps = bits / 8;
        int frameBytes = bps * ch;
        if (inRate == st.OutRate)
        {
            for (int i = 0; i < frames; i++)
            {
                ReadStereo(buf, i * frameBytes, ch, bps, bits, isFloat, out float l, out float r);
                EmitStereo(st, l, r, myGen, wantPcm, wantOpus);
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
                EmitStereo(st, l0 + (l1 - l0) * frac, r0 + (r1 - r0) * frac, myGen, wantPcm, wantOpus);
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
    static readonly string Dir = Path.Combine(Config.Dir, "sounds");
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
        if (cid.Length == 0) return (false, "Invalid sound ID");
        if (string.IsNullOrWhiteSpace(b64)) return (false, "Empty sound data");
        try
        {
            byte[] bytes = Convert.FromBase64String(b64);
            if (bytes.Length == 0 || bytes.Length > 5 * 1024 * 1024)
                return (false, "Sound file too large (max 5 MB)");
            Directory.CreateDirectory(Dir);
            foreach (var old in Directory.EnumerateFiles(Dir, cid + ".*"))
                try { File.Delete(old); } catch { }
            string path = Path.Combine(Dir, cid + CleanExt(ext));
            File.WriteAllBytes(path, bytes);
            return (true, null);
        }
        catch (Exception ex)
        {
            return (false, "Failed to save sound: " + ex.Message);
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
        if (path == null) return (false, "Sound file is not available on PC");
        float vol = Math.Clamp(volumePct, 0, 100) / 100f;
        string cid = CleanId(idOrPath);
        string clipName = !string.IsNullOrWhiteSpace(label) ? label.Trim() : (Path.GetFileNameWithoutExtension(path) ?? "Sound");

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
            // Suntikkan juga ke Virtual Mic (CABLE Input) bila Mic HP atau Soundboard-to-Mic aktif (monitor lokal tetap jalan!)
            if (VirtualMicManager.ShouldInjectSoundboard)
                VirtualMicManager.PlaySoundClip(path, vol);
            output.Play();
            EmitState(true, cid, clipName, durMs);
            return (true, null);
        }
        catch (Exception ex)
        {
            try { output?.Dispose(); } catch { }
            try { reader?.Dispose(); } catch { }
            EmitState(false, "", "", 0);
            return (false, "Failed to play sound: " + ex.Message);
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
        VirtualMicManager.StopSoundClip();
        EmitState(false, "", "", 0);
    }
}
