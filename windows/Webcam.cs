using System.Buffers.Binary;
using System.Runtime.InteropServices;

namespace PCRemote;

sealed record WebcamState(
    bool Active,
    bool Available,
    string Codec,
    int Width,
    int Height,
    int Fps,
    string Error);

/// <summary>
/// Host Pro Webcam 1080p berbasis Windows 11 Native Virtual Camera (MFCreateVirtualCamera via AllDeckVCam.dll):
/// - Zero idle camera: kamera virtual ("AllDeck Pro Webcam") hanya dibuat saat Pro Webcam dinyalakan dan
///   langsung hilang total saat berhenti/putus/keluar (MFVirtualCameraLifetime_Session + Remove()).
/// - Zero UAC saat runtime (MFVirtualCameraAccess_CurrentUser) + 0 MB RAM idle (SHM dihapus saat stop).
/// - Menerima frame biner PCWC (H.264 Annex-B utama + JPEG fallback otomatis) melalui sub-kanal TLS webcam.sub.
/// </summary>
static class WebcamManager
{
    const string DllName = "AllDeckVCam.dll";
    static readonly object Gate = new();
    static bool dllLoaded;
    static bool dllChecked;
    static bool active;
    static int ownerClientId = -1;
    static string activeCodec = "";
    static int activeW;
    static int activeH;
    static int activeFps;
    static int fpsFrames;
    static long fpsWindowStart;
    static System.Threading.Timer? hbTimer;

    public static event Action<WebcamState>? StateChanged;

    [DllImport(DllName, CallingConvention = CallingConvention.StdCall)]
    static extern int AllDeckVCam_IsAvailable();

    [DllImport(DllName, CallingConvention = CallingConvention.StdCall, CharSet = CharSet.Unicode)]
    static extern int AllDeckVCam_Start(string friendlyName);

    [DllImport(DllName, CallingConvention = CallingConvention.StdCall)]
    static extern unsafe int AllDeckVCam_PushH264(byte* data, int len, int hintW, int hintH, int rotDeg, int mirror, long ptsUs);

    [DllImport(DllName, CallingConvention = CallingConvention.StdCall)]
    static extern unsafe int AllDeckVCam_PushJpeg(byte* data, int len, int rotDeg, int mirror);

    [DllImport(DllName, CallingConvention = CallingConvention.StdCall)]
    static extern void AllDeckVCam_Heartbeat();

    [DllImport(DllName, CallingConvention = CallingConvention.StdCall)]
    static extern void AllDeckVCam_Stop();

    [DllImport(DllName, CallingConvention = CallingConvention.StdCall, CharSet = CharSet.Unicode)]
    static extern void AllDeckVCam_GetLastError([Out] char[] buf, int cap);

    static bool EnsureDllLoaded()
    {
        if (dllChecked) return dllLoaded;
        lock (Gate)
        {
            if (dllChecked) return dllLoaded;
            dllChecked = true;
            try
            {
                string path = Path.Combine(AppContext.BaseDirectory, DllName);
                if (File.Exists(path) && NativeLibrary.TryLoad(path, out _))
                {
                    dllLoaded = true;
                    return true;
                }
                if (NativeLibrary.TryLoad(DllName, out _))
                {
                    dllLoaded = true;
                    return true;
                }
            }
            catch { }
            dllLoaded = false;
            return false;
        }
    }

    static string ReadNativeError()
    {
        if (!EnsureDllLoaded()) return "AllDeckVCam.dll not found in AllDeck folder.";
        try
        {
            var buf = new char[256];
            AllDeckVCam_GetLastError(buf, buf.Length);
            int nul = Array.IndexOf(buf, '\0');
            return (nul >= 0 ? new string(buf, 0, nul) : new string(buf)).Trim();
        }
        catch { return ""; }
    }

    public static bool IsActive { get { lock (Gate) return active; } }

    public static string ActiveModeLabel
    {
        get
        {
            lock (Gate)
            {
                if (!active) return "";
                string res = activeH >= 1000 ? "1080p" : activeH >= 600 ? "720p" : "";
                return res.Length > 0 ? $"Webcam {res}" : "Webcam";
            }
        }
    }

    public static bool IsAvailable()
    {
        if (!DriverManager.IsWin11()) return false;
        if (!EnsureDllLoaded()) return false;
        try { return AllDeckVCam_IsAvailable() != 0; }
        catch { return false; }
    }

    public static WebcamState GetState(string err = "")
    {
        lock (Gate)
        {
            return new WebcamState(
                active,
                IsAvailable(),
                active ? activeCodec : "",
                active ? activeW : 0,
                active ? activeH : 0,
                active ? activeFps : 0,
                err);
        }
    }

    static void Notify(string err = "")
    {
        var st = GetState(err);
        try { StateChanged?.Invoke(st); } catch { }
    }

    public static WebcamState Start(int clientId, int width, int height)
    {
        if (!DriverManager.IsWin11())
        {
            var err = new WebcamState(false, false, "", 0, 0, 0, "Pro Webcam requires Windows 11 (Build 22000+).");
            try { StateChanged?.Invoke(err); } catch { }
            return err;
        }
        if (!EnsureDllLoaded())
        {
            var err = new WebcamState(false, false, "", 0, 0, 0, "AllDeckVCam.dll is missing. Reinstall AllDeck Windows.");
            try { StateChanged?.Invoke(err); } catch { }
            return err;
        }

        lock (Gate)
        {
            int ok;
            try { ok = AllDeckVCam_Start("AllDeck Pro Webcam"); }
            catch (Exception ex)
            {
                var err = new WebcamState(false, false, "", 0, 0, 0, "Failed to start Pro Webcam: " + ex.Message);
                try { StateChanged?.Invoke(err); } catch { }
                return err;
            }
            if (ok == 0)
            {
                string msg = ReadNativeError();
                if (string.IsNullOrEmpty(msg))
                    msg = "Failed to start Pro Webcam. Click Extra Drivers in AllDeck on Windows.";
                var err = new WebcamState(false, IsAvailable(), "", 0, 0, 0, msg);
                try { StateChanged?.Invoke(err); } catch { }
                return err;
            }

            ownerClientId = clientId;
            active = true;
            activeCodec = "";
            activeW = width > 0 ? width : 1920;
            activeH = height > 0 ? height : 1080;
            activeFps = 0;
            fpsFrames = 0;
            fpsWindowStart = Environment.TickCount64;
            hbTimer?.Dispose();
            hbTimer = new System.Threading.Timer(_ =>
            {
                lock (Gate)
                {
                    if (!active || !dllLoaded) return;
                    try { AllDeckVCam_Heartbeat(); } catch { }
                }
            }, null, 800, 800);
        }

        Notify();
        return GetState();
    }

    /// <summary>
    /// Memproses 1 frame biner PCWC (12-byte header + payload Annex-B H.264 atau JPEG) tanpa alokasi ulang buffer.
    /// Header: [0..3]="PCWC", [4]=codec(1=H264,2=JPEG), [5]=flags(rotQuarter|mirror<<2), [6..7]=w, [8..9]=h, [10..11]=0
    /// </summary>
    public static unsafe void PushPacket(int clientId, byte[] buf, int len)
    {
        if (len <= 12) return;
        if (buf[0] != (byte)'P' || buf[1] != (byte)'C' || buf[2] != (byte)'W' || buf[3] != (byte)'C') return;

        byte codec = buf[4];
        byte flags = buf[5];
        int rotDeg = (flags & 0x03) * 90;
        int mirror = (flags & 0x04) != 0 ? 1 : 0;
        int w = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(6, 2));
        int h = BinaryPrimitives.ReadUInt16LittleEndian(buf.AsSpan(8, 2));
        int payloadLen = len - 12;
        if (payloadLen <= 0) return;

        bool changed = false;
        lock (Gate)
        {
            if (!active || !dllLoaded || (ownerClientId >= 0 && ownerClientId != clientId)) return;
            int pushed = 0;
            try
            {
                fixed (byte* p = buf)
                {
                    if (codec == 1)
                    {
                        long ptsUs = Environment.TickCount64 * 1000L;
                        pushed = AllDeckVCam_PushH264(p + 12, payloadLen, w, h, rotDeg, mirror, ptsUs);
                    }
                    else if (codec == 2)
                    {
                        pushed = AllDeckVCam_PushJpeg(p + 12, payloadLen, rotDeg, mirror);
                    }
                }
            }
            catch { return; }

            if (pushed > 0)
            {
                string cLabel = codec == 1 ? "h264" : "jpeg";
                if (activeCodec != cLabel) { activeCodec = cLabel; changed = true; }
                if (w >= 64 && h >= 64 && (activeW != w || activeH != h))
                {
                    activeW = w;
                    activeH = h;
                    changed = true;
                }
                fpsFrames++;
                long now = Environment.TickCount64;
                long dt = now - fpsWindowStart;
                if (dt >= 1000)
                {
                    activeFps = (int)Math.Round(fpsFrames * 1000.0 / dt);
                    fpsFrames = 0;
                    fpsWindowStart = now;
                    changed = true;
                }
            }
        }
        if (changed) Notify();
    }

    public static void Stop(int clientId = -1)
    {
        bool wasActive = false;
        lock (Gate)
        {
            if (clientId >= 0 && ownerClientId >= 0 && clientId != ownerClientId) return;
            wasActive = active;
            active = false;
            ownerClientId = -1;
            activeCodec = "";
            activeFps = 0;
            hbTimer?.Dispose();
            hbTimer = null;
            if (dllLoaded && wasActive)
            {
                // Jalankan COM Remove()/Release() pada MTA thread agar tidak pernah cross-apartment dari WinForms STA thread!
                if (Thread.CurrentThread.GetApartmentState() == ApartmentState.STA)
                {
                    try { Task.Run(AllDeckVCam_Stop).Wait(3000); } catch { }
                }
                else
                {
                    try { AllDeckVCam_Stop(); } catch { }
                }
            }
        }
        if (wasActive)
        {
            Notify();
            MemoryTrimmer.ScheduleTrim(1200, compactLoh: true);
        }
    }

    public static void Shutdown() => Stop(clientId: -1);
}
