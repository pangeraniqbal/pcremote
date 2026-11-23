using System.Diagnostics;
using System.Runtime.InteropServices;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;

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
