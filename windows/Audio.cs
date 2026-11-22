using System.Diagnostics;
using Microsoft.Win32;
using NAudio.CoreAudioApi;
using NAudio.CoreAudioApi.Interfaces;

namespace PCRemote;

record AudioSnap(int Vol, bool Muted, string Mic, string Cam);
record MixerItem(int Pid, string Name, int Vol, bool Muted);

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
            return new AudioSnap(vol, muted, MicState(), CameraState());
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

    // ---- Kamera: aktif/nonaktif untuk SEMUA aplikasi (Windows ConsentStore) ----
    const string CamKey = @"Software\Microsoft\Windows\CurrentVersion\CapabilityAccessManager\ConsentStore\webcam";
    const string CamDesktopKey = CamKey + @"\NonPackaged";

    static string CameraState()
    {
        try
        {
            static bool IsDenied(RegistryKey root, string subKey)
            {
                using var k = root.OpenSubKey(subKey, false);
                return string.Equals(k?.GetValue("Value") as string, "Deny", StringComparison.OrdinalIgnoreCase);
            }
            if (IsDenied(Registry.LocalMachine, CamKey) ||
                IsDenied(Registry.CurrentUser, CamKey) ||
                IsDenied(Registry.CurrentUser, CamDesktopKey))
                return "off";
            return "on";
        }
        catch { return "on"; }
    }

    public static bool ToggleCamera()
    {
        lock (Gate)
        {
            try
            {
                bool currentlyOn = CameraState() == "on";
                string target = currentlyOn ? "Deny" : "Allow";

                using (var k = Registry.CurrentUser.CreateSubKey(CamKey, true))
                    k?.SetValue("Value", target, RegistryValueKind.String);
                using (var k = Registry.CurrentUser.CreateSubKey(CamDesktopKey, true))
                    k?.SetValue("Value", target, RegistryValueKind.String);

                try
                {
                    using var lm = Registry.LocalMachine.CreateSubKey(CamKey, true);
                    lm?.SetValue("Value", target, RegistryValueKind.String);
                }
                catch { }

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
        var res = new Dictionary<uint, MixerItem>();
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
                        if (pid == 0 || res.ContainsKey(pid)) continue;
                        if (s.State == AudioSessionState.AudioSessionStateExpired) continue;
                        var sv = s.SimpleAudioVolume;
                        res[pid] = new MixerItem((int)pid, ProcName((int)pid), (int)Math.Round(sv.Volume * 100), sv.Mute);
                    }
                    catch { }
                }
            }
            catch { }
        }
        return res.Values.OrderBy(x => x.Name, StringComparer.OrdinalIgnoreCase).ToList();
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
                var sm = d.AudioSessionManager;
                sm.RefreshSessions();
                var ss = sm.Sessions;
                for (int i = 0; i < ss.Count; i++)
                {
                    try
                    {
                        var s = ss[i];
                        if ((int)s.GetProcessID != pid) continue;
                        if (vol.HasValue) s.SimpleAudioVolume.Volume = Math.Clamp(vol.Value, 0, 100) / 100f;
                        if (mute.HasValue) s.SimpleAudioVolume.Mute = mute.Value;
                    }
                    catch { }
                }
            }
            catch { }
        }
    }
}
