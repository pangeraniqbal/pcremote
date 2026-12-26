using System.Diagnostics;
using System.IO.Compression;
using System.Net.Http;
using System.Runtime.InteropServices;
using System.Security.Principal;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;
using Microsoft.Win32;

namespace PCRemote;

sealed record DriverStatus(
    bool ViGEmInstalled,
    bool VddInstalled,
    bool VbCableInstalled,
    bool VCamInstalled,
    bool ViGEmByUs,
    bool VddByUs,
    bool VbCableByUs)
{
    public bool AllInstalled => ViGEmInstalled && VddInstalled && VbCableInstalled && (!DriverManager.IsWin11() || VCamInstalled);
}

/// <summary>
/// Pengelola pemasangan &amp; penghapusan otomatis driver opsional AllDeck:
/// 1. ViGEmBus v1.22.0 (controller Xbox 360 virtual untuk Mode Gamepad)
/// 2. Virtual Display Driver MttVDD v26.12.3 (layar ke-2 virtual untuk Mode Layar Eksternal, bertanda tangan SignPath/GlobalSign)
/// 3. VB-Audio Virtual Cable Pack 46 (mikrofon nirkabel &amp; Soundboard Injector, WHQL, otomatis disembunyikan saat idle!)
/// Mencatat driver mana yang dipasang oleh AllDeck di %AppData%\PCRemote\installed_drivers.json agar
/// uninstall AllDeck menghapus total tanpa jejak semua driver miliknya sendiri tanpa mengganggu driver pihak ketiga yang sudah ada.
/// </summary>
static class DriverManager
{
    const string ViGEmUrl = "https://github.com/nefarius/ViGEmBus/releases/download/v1.22.0/ViGEmBus_1.22.0_x64_x86_arm64.exe";
    const string VddZipUrl = "https://github.com/VirtualDrivers/Virtual-Display-Driver/releases/download/26.12.3/VirtualDisplayDriver-x64.Driver.Only.zip";
    static readonly string[] VbCableUrls =
    {
        "https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack46.zip",
        "https://download.vb-audio.com/Download_CABLE/VBCABLE_Driver_Pack45.zip",
    };
    const string VddDir = @"C:\VirtualDisplayDriver";
    const string VddHwId = @"Root\MttVDD";
    static readonly string VbCableStageDir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "AllDeck", "vbcable");
    static readonly string ProgramDataAllDeckDir = Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "AllDeck");
    const string VCamClsid = "{B8A4E210-7C41-4F92-9A55-D31E8B740C62}";
    static string VCamDllPath => Path.Combine(AppContext.BaseDirectory, "AllDeckVCam.dll");

    public static bool IsWin11() => OperatingSystem.IsWindowsVersionAtLeast(10, 0, 22000);

    public static bool IsVCamRegistered()
    {
        if (!IsWin11()) return false;
        try
        {
            using var rk = Registry.LocalMachine.OpenSubKey($@"SOFTWARE\Classes\CLSID\{VCamClsid}\InprocServer32");
            string? val = rk?.GetValue(null)?.ToString();
            return !string.IsNullOrWhiteSpace(val) && File.Exists(val);
        }
        catch { return false; }
    }

    /// <summary>
    /// Mendaftarkan COM AllDeckVCam.dll di HKLM + mengatur izin folder %ProgramData%\AllDeck agar
    /// Windows Camera Frame Server (LOCAL SERVICE / ALL APPLICATION PACKAGES) bisa membaca frame SHM secara aman.
    /// </summary>
    public static (bool Ok, string Message) RegisterVCam()
    {
        if (!IsWin11()) return (true, "Windows 11 is required for Pro Webcam.");
        if (!IsElevated()) return (false, "Administrator privileges are required.");

        string dll = VCamDllPath;
        if (!File.Exists(dll)) return (false, "AllDeckVCam.dll not found alongside AllDeck.exe.");

        try
        {
            Directory.CreateDirectory(ProgramDataAllDeckDir);
            // Beri izin berbasis SID universal (independen bahasa Windows):
            // *S-1-5-19 = LOCAL SERVICE (Read), *S-1-5-32-545 = Users (Modify), *S-1-15-2-1 = ALL APPLICATION PACKAGES (Read)
            RunQuiet("icacls.exe", $"\"{ProgramDataAllDeckDir}\" /grant \"*S-1-5-19:(OI)(CI)R\" /grant \"*S-1-5-32-545:(OI)(CI)M\" /grant \"*S-1-15-2-1:(OI)(CI)R\"", 15_000);
            RunQuiet("icacls.exe", $"\"{dll}\" /grant \"*S-1-5-19:(RX)\" /grant \"*S-1-15-2-1:(RX)\"", 15_000);
        }
        catch { }

        int code = RunQuiet("regsvr32.exe", $"/s \"{dll}\"", 20_000);
        if (IsVCamRegistered()) return (true, "Pro Webcam component registered.");
        return (false, $"Failed to register AllDeckVCam.dll (code {code}).");
    }

    /// <summary>Menghapus total registrasi COM AllDeckVCam.dll &amp; buffer SHM tanpa sisa di Registry.</summary>
    public static void UnregisterVCam()
    {
        try { WebcamManager.Shutdown(); } catch { }
        try
        {
            string dll = VCamDllPath;
            if (File.Exists(dll)) RunQuiet("regsvr32.exe", $"/u /s \"{dll}\"", 20_000);
        }
        catch { }
        try
        {
            Registry.LocalMachine.DeleteSubKeyTree($@"SOFTWARE\Classes\CLSID\{VCamClsid}", throwOnMissingSubKey: false);
        }
        catch { }
        try
        {
            string shm = Path.Combine(ProgramDataAllDeckDir, "vcam_shm.bin");
            if (File.Exists(shm)) File.Delete(shm);
        }
        catch { }
    }

    static readonly Guid GUID_DEVCLASS_DISPLAY = new("4D36E968-E325-11CE-BFC1-08002BE10318");
    static readonly Guid GUID_DEVCLASS_MEDIA = new("4D36E96C-E325-11CE-BFC1-08002BE10318");
    static readonly Guid GUID_DEVCLASS_AUDIOENDPOINT = new("C166523C-FE0C-4A94-A586-F1A80CFBBF3E");
    const uint DIGCF_PRESENT = 0x00000002;
    const uint DICD_GENERATE_ID = 0x00000001;
    const uint SPDRP_DEVICEDESC = 0x00000000;
    const uint SPDRP_HARDWAREID = 0x00000001;
    const uint SPDRP_FRIENDLYNAME = 0x0000000C;
    const uint DIF_REGISTERDEVICE = 0x00000019;
    const uint DIF_PROPERTYCHANGE = 0x00000012;
    const uint DIF_REMOVE = 0x00000005;
    const uint DICS_ENABLE = 0x00000001;
    const uint DICS_DISABLE = 0x00000002;
    const uint DICS_FLAG_GLOBAL = 0x00000001;
    const uint DN_STARTED = 0x00000008;
    const uint CM_PROB_DISABLED = 22;
    const uint INSTALLFLAG_FORCE = 0x00000001;
    static readonly IntPtr INVALID_HANDLE_VALUE = new(-1);

    [StructLayout(LayoutKind.Sequential)]
    struct SP_CLASSINSTALL_HEADER
    {
        public uint cbSize;
        public uint InstallFunction;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct SP_PROPCHANGE_PARAMS
    {
        public SP_CLASSINSTALL_HEADER ClassInstallHeader;
        public uint StateChange;
        public uint Scope;
        public uint HwProfile;
    }

    [StructLayout(LayoutKind.Sequential)]
    struct SP_DEVINFO_DATA
    {
        public uint cbSize;
        public Guid ClassGuid;
        public uint DevInst;
        public IntPtr Reserved;
    }

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern IntPtr SetupDiGetClassDevsW(ref Guid ClassGuid, string? Enumerator, IntPtr hwndParent, uint Flags);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiEnumDeviceInfo(IntPtr DeviceInfoSet, uint MemberIndex, ref SP_DEVINFO_DATA DeviceInfoData);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool SetupDiGetDeviceRegistryPropertyW(
        IntPtr DeviceInfoSet, ref SP_DEVINFO_DATA DeviceInfoData, uint Property,
        out uint PropertyRegDataType, byte[]? PropertyBuffer, uint PropertyBufferSize, out uint RequiredSize);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern IntPtr SetupDiCreateDeviceInfoList(ref Guid ClassGuid, IntPtr hwndParent);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool SetupDiCreateDeviceInfoW(
        IntPtr DeviceInfoSet, string DeviceName, ref Guid ClassGuid, string? DeviceDescription,
        IntPtr hwndParent, uint CreationFlags, ref SP_DEVINFO_DATA DeviceInfoData);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool SetupDiSetDeviceRegistryPropertyW(
        IntPtr DeviceInfoSet, ref SP_DEVINFO_DATA DeviceInfoData, uint Property, byte[] PropertyBuffer, uint PropertyBufferSize);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiCallClassInstaller(uint InstallFunction, IntPtr DeviceInfoSet, ref SP_DEVINFO_DATA DeviceInfoData);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiSetClassInstallParamsW(
        IntPtr DeviceInfoSet, ref SP_DEVINFO_DATA DeviceInfoData, ref SP_PROPCHANGE_PARAMS ClassInstallParams, uint ClassInstallParamsSize);

    [DllImport("cfgmgr32.dll")]
    static extern uint CM_Get_DevNode_Status(out uint pulStatus, out uint pulProblemNumber, uint dnDevInst, uint ulFlags);

    [DllImport("setupapi.dll", SetLastError = true)]
    static extern bool SetupDiDestroyDeviceInfoList(IntPtr DeviceInfoSet);

    [DllImport("setupapi.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool SetupDiGetDeviceInstanceIdW(
        IntPtr DeviceInfoSet, ref SP_DEVINFO_DATA DeviceInfoData,
        StringBuilder DeviceInstanceId, uint DeviceInstanceIdSize, out uint RequiredSize);

    [DllImport("newdev.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    static extern bool UpdateDriverForPlugAndPlayDevicesW(
        IntPtr hwndParent, string HardwareId, string FullInfPath, uint InstallFlags,
        [MarshalAs(UnmanagedType.Bool)] out bool bRebootRequired);

    sealed class MarkerState
    {
        public bool VigemByUs { get; set; }
        public bool VddByUs { get; set; }
        public bool VbCableByUs { get; set; }
    }

    static string MarkerPath => Path.Combine(Config.Dir, "installed_drivers.json");

    static MarkerState LoadMarker()
    {
        try
        {
            if (File.Exists(MarkerPath))
                return JsonSerializer.Deserialize<MarkerState>(File.ReadAllText(MarkerPath)) ?? new MarkerState();
        }
        catch { }
        return new MarkerState();
    }

    static void SaveMarker(MarkerState m)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(MarkerPath)!);
            File.WriteAllText(MarkerPath, JsonSerializer.Serialize(m, new JsonSerializerOptions { WriteIndented = true }));
        }
        catch { }
    }

    public static bool IsElevated()
    {
        try
        {
            using var id = WindowsIdentity.GetCurrent();
            return new WindowsPrincipal(id).IsInRole(WindowsBuiltInRole.Administrator);
        }
        catch { return false; }
    }

    /// <summary>Cek cepat (&lt; 2 ms, tanpa Admin) apakah driver kernel ViGEmBus terpasang.</summary>
    public static bool IsViGEmInstalled()
    {
        try
        {
            using var k = Registry.LocalMachine.OpenSubKey(@"SYSTEM\CurrentControlSet\Services\ViGEmBus");
            if (k != null && !string.IsNullOrWhiteSpace(k.GetValue("ImagePath")?.ToString()))
                return true;
        }
        catch { }
        return false;
    }

    /// <summary>Cek cepat (&lt; 2 ms, tanpa Admin) apakah node perangkat Virtual Display Driver (MttVDD) aktif.</summary>
    public static bool IsVddInstalled() => FindMttVddPresent(presentOnly: true);

    /// <summary>Cek cepat (&lt; 2 ms, tanpa Admin) apakah driver audio VB-CABLE terpasang (walau endpoint sedang disembunyikan saat idle).</summary>
    public static bool IsVbCableInstalled()
    {
        try
        {
            if (FindClassDevicesMatching(GUID_DEVCLASS_MEDIA, presentOnly: true, "VBAudioVAC", "VB-Audio Virtual Cable").Count > 0)
                return true;
        }
        catch { }
        return VirtualMicManager.HasVbCableEndpoints();
    }

    static List<string> FindClassDevicesMatching(Guid classGuid, bool presentOnly, params string[] needles)
    {
        var ids = new List<string>();
        Guid cls = classGuid;
        IntPtr set = SetupDiGetClassDevsW(ref cls, null, IntPtr.Zero, presentOnly ? DIGCF_PRESENT : 0);
        if (set == IntPtr.Zero || set == INVALID_HANDLE_VALUE) return ids;
        try
        {
            var data = new SP_DEVINFO_DATA { cbSize = (uint)Marshal.SizeOf<SP_DEVINFO_DATA>() };
            var buf = new byte[1024];
            var idSb = new StringBuilder(512);
            for (uint i = 0; SetupDiEnumDeviceInfo(set, i, ref data); i++)
            {
                bool hit = false;
                foreach (uint prop in new[] { SPDRP_HARDWAREID, SPDRP_FRIENDLYNAME, SPDRP_DEVICEDESC })
                {
                    if (SetupDiGetDeviceRegistryPropertyW(set, ref data, prop, out _, buf, (uint)buf.Length, out uint req) && req > 0)
                    {
                        string s = Encoding.Unicode.GetString(buf, 0, (int)Math.Min(req, (uint)buf.Length));
                        foreach (var n in needles)
                        {
                            if (s.Contains(n, StringComparison.OrdinalIgnoreCase)) { hit = true; break; }
                        }
                        if (hit) break;
                    }
                }
                if (hit)
                {
                    idSb.Clear();
                    if (SetupDiGetDeviceInstanceIdW(set, ref data, idSb, (uint)idSb.Capacity, out _))
                        ids.Add(idSb.ToString());
                    else
                        ids.Add($"idx:{i}");
                }
            }
        }
        catch { }
        finally { SetupDiDestroyDeviceInfoList(set); }
        return ids;
    }

    static void RemoveClassDevicesMatching(Guid classGuid, params string[] needles)
    {
        var instanceIds = new List<string>();
        Guid cls = classGuid;
        // Flags = 0: hapus perangkat AKTIF maupun GHOST (non-present) agar tidak tersisa 1 pun jejak!
        IntPtr set = SetupDiGetClassDevsW(ref cls, null, IntPtr.Zero, 0);
        if (set != IntPtr.Zero && set != INVALID_HANDLE_VALUE)
        {
            try
            {
                var data = new SP_DEVINFO_DATA { cbSize = (uint)Marshal.SizeOf<SP_DEVINFO_DATA>() };
                var buf = new byte[1024];
                var idSb = new StringBuilder(512);
                for (uint i = 0; SetupDiEnumDeviceInfo(set, i, ref data); i++)
                {
                    bool hit = false;
                    foreach (uint prop in new[] { SPDRP_HARDWAREID, SPDRP_FRIENDLYNAME, SPDRP_DEVICEDESC })
                    {
                        if (SetupDiGetDeviceRegistryPropertyW(set, ref data, prop, out _, buf, (uint)buf.Length, out uint req) && req > 0)
                        {
                            string s = Encoding.Unicode.GetString(buf, 0, (int)Math.Min(req, (uint)buf.Length));
                            foreach (var n in needles)
                            {
                                if (s.Contains(n, StringComparison.OrdinalIgnoreCase)) { hit = true; break; }
                            }
                            if (hit) break;
                        }
                    }
                    if (!hit) continue;
                    idSb.Clear();
                    if (SetupDiGetDeviceInstanceIdW(set, ref data, idSb, (uint)idSb.Capacity, out _) && idSb.Length > 0)
                        instanceIds.Add(idSb.ToString());
                    SetupDiCallClassInstaller(DIF_REMOVE, set, ref data);
                }
            }
            catch { }
            finally { SetupDiDestroyDeviceInfoList(set); }
        }

        foreach (var inst in instanceIds.Distinct(StringComparer.OrdinalIgnoreCase))
        {
            RunQuiet("pnputil.exe", $"/remove-device \"{inst}\" /subtree /force", 25_000);
        }
    }

    static bool FindMttVddPresent(bool presentOnly) =>
        FindClassDevicesMatching(GUID_DEVCLASS_DISPLAY, presentOnly, "MttVDD").Count > 0;

    /// <summary>Cek cepat (&lt; 2 ms, tanpa Admin) apakah perangkat Root\MttVDD sedang aktif (Enabled / tidak di-disable).</summary>
    public static bool IsVddDeviceEnabled()
    {
        Guid cls = GUID_DEVCLASS_DISPLAY;
        IntPtr set = SetupDiGetClassDevsW(ref cls, null, IntPtr.Zero, DIGCF_PRESENT);
        if (set == IntPtr.Zero || set == INVALID_HANDLE_VALUE) return false;
        try
        {
            var data = new SP_DEVINFO_DATA { cbSize = (uint)Marshal.SizeOf<SP_DEVINFO_DATA>() };
            var buf = new byte[1024];
            for (uint i = 0; SetupDiEnumDeviceInfo(set, i, ref data); i++)
            {
                bool hit = false;
                foreach (uint prop in new[] { SPDRP_HARDWAREID, SPDRP_FRIENDLYNAME, SPDRP_DEVICEDESC })
                {
                    if (SetupDiGetDeviceRegistryPropertyW(set, ref data, prop, out _, buf, (uint)buf.Length, out uint req) && req > 0)
                    {
                        string s = Encoding.Unicode.GetString(buf, 0, (int)Math.Min(req, (uint)buf.Length));
                        if (s.Contains("MttVDD", StringComparison.OrdinalIgnoreCase) ||
                            s.Contains("Virtual Display Driver", StringComparison.OrdinalIgnoreCase))
                        {
                            hit = true;
                            break;
                        }
                    }
                }
                if (!hit) continue;
                if (CM_Get_DevNode_Status(out uint status, out uint prob, data.DevInst, 0) == 0)
                {
                    if (prob != CM_PROB_DISABLED && (status & DN_STARTED) != 0)
                        return true;
                }
            }
        }
        catch { }
        finally { SetupDiDestroyDeviceInfoList(set); }
        return false;
    }

    /// <summary>
    /// Mengaktifkan (Enable) atau menyembunyikan total (Disable) node perangkat Root\MttVDD di Device Manager.
    /// Saat Disable: monitor #2 lenyap 100% dari Windows Display Settings, Win+P, &amp; game (0% GPU/RAM WUDFHost).
    /// Membutuhkan hak Administrator (instan &lt; 150 ms, tanpa jendela konsol).
    /// </summary>
    public static bool SetVddDeviceEnabled(bool enabled)
    {
        if (!IsElevated()) return false;
        var matchedIds = new List<string>();
        bool anyOk = false;
        Guid cls = GUID_DEVCLASS_DISPLAY;
        IntPtr set = SetupDiGetClassDevsW(ref cls, null, IntPtr.Zero, DIGCF_PRESENT);
        if (set != IntPtr.Zero && set != INVALID_HANDLE_VALUE)
        {
            try
            {
                var data = new SP_DEVINFO_DATA { cbSize = (uint)Marshal.SizeOf<SP_DEVINFO_DATA>() };
                var buf = new byte[1024];
                var idSb = new StringBuilder(512);
                for (uint i = 0; SetupDiEnumDeviceInfo(set, i, ref data); i++)
                {
                    bool hit = false;
                    foreach (uint prop in new[] { SPDRP_HARDWAREID, SPDRP_FRIENDLYNAME, SPDRP_DEVICEDESC })
                    {
                        if (SetupDiGetDeviceRegistryPropertyW(set, ref data, prop, out _, buf, (uint)buf.Length, out uint req) && req > 0)
                        {
                            string s = Encoding.Unicode.GetString(buf, 0, (int)Math.Min(req, (uint)buf.Length));
                            if (s.Contains("MttVDD", StringComparison.OrdinalIgnoreCase) ||
                                s.Contains("Virtual Display Driver", StringComparison.OrdinalIgnoreCase))
                            {
                                hit = true;
                                break;
                            }
                        }
                    }
                    if (!hit) continue;
                    idSb.Clear();
                    if (SetupDiGetDeviceInstanceIdW(set, ref data, idSb, (uint)idSb.Capacity, out _) && idSb.Length > 0)
                        matchedIds.Add(idSb.ToString());

                    var p = new SP_PROPCHANGE_PARAMS
                    {
                        ClassInstallHeader = new SP_CLASSINSTALL_HEADER
                        {
                            cbSize = (uint)Marshal.SizeOf<SP_CLASSINSTALL_HEADER>(),
                            InstallFunction = DIF_PROPERTYCHANGE,
                        },
                        StateChange = enabled ? DICS_ENABLE : DICS_DISABLE,
                        Scope = DICS_FLAG_GLOBAL,
                        HwProfile = 0,
                    };
                    if (SetupDiSetClassInstallParamsW(set, ref data, ref p, (uint)Marshal.SizeOf<SP_PROPCHANGE_PARAMS>()) &&
                        SetupDiCallClassInstaller(DIF_PROPERTYCHANGE, set, ref data))
                    {
                        anyOk = true;
                    }
                }
            }
            catch { }
            finally { SetupDiDestroyDeviceInfoList(set); }
        }

        if (!anyOk && matchedIds.Count > 0)
        {
            string verb = enabled ? "/enable-device" : "/disable-device";
            foreach (var inst in matchedIds)
            {
                if (RunQuiet("pnputil.exe", $"{verb} \"{inst}\"", 15_000) == 0) anyOk = true;
            }
        }
        return anyOk;
    }

    public static DriverStatus GetStatus()
    {
        var m = LoadMarker();
        return new DriverStatus(
            IsViGEmInstalled(),
            IsVddInstalled(),
            IsVbCableInstalled(),
            IsVCamRegistered(),
            m.VigemByUs,
            m.VddByUs,
            m.VbCableByUs);
    }

    /// <summary>Menjalankan PCRemote.exe sendiri secara elevated dengan argumen CLI khusus (1 klik UAC).</summary>
    public static bool RunElevatedAction(string arg)
    {
        string? exe = Environment.ProcessPath;
        if (string.IsNullOrEmpty(exe)) return false;
        try
        {
            var psi = new ProcessStartInfo(exe, arg)
            {
                UseShellExecute = true,
                WindowStyle = ProcessWindowStyle.Hidden,
            };
            if (!IsElevated()) psi.Verb = "runas";
            using var p = Process.Start(psi);
            if (p == null) return false;
            p.WaitForExit(240_000);
            return p.ExitCode == 0;
        }
        catch { return false; }
    }

    /// <summary>Memasang ViGEmBus, Virtual Display Driver, VB-CABLE, &amp; Pro Webcam COM secara otomatis &amp; senyap (wajib Administrator).</summary>
    public static (bool Ok, string Message) InstallMissingDrivers(
        bool installVigem = true,
        bool installVdd = true,
        bool installVbCable = true,
        bool installVCam = true)
    {
        if (!IsElevated()) return (false, "Administrator privileges are required.");

        var marker = LoadMarker();
        var errs = new List<string>();
        bool hadSingleMonitor = Screen.AllScreens.Length <= 1;

        using var http = new HttpClient { Timeout = TimeSpan.FromSeconds(120) };
        http.DefaultRequestHeaders.UserAgent.ParseAdd("AllDeck/26.5 (Windows)");

        if (installVigem && !IsViGEmInstalled())
        {
            var (ok, err) = InstallViGEm(http);
            if (ok) { marker.VigemByUs = true; SaveMarker(marker); }
            else errs.Add("ViGEmBus: " + err);
        }

        if (installVdd && !IsVddInstalled())
        {
            var (ok, err) = InstallVdd(http, hadSingleMonitor);
            if (ok) { marker.VddByUs = true; SaveMarker(marker); }
            else errs.Add("Virtual Display: " + err);
        }
        else if (installVdd && IsVddInstalled())
        {
            EnsureVddSettingsXml(overwriteIfMissingOnly: !marker.VddByUs);
        }

        if (installVbCable && !IsVbCableInstalled())
        {
            var (ok, err) = InstallVbCable(http);
            if (ok) { marker.VbCableByUs = true; SaveMarker(marker); }
            else errs.Add("VB-CABLE: " + err);
        }
        else if (installVbCable && IsVbCableInstalled() && marker.VbCableByUs)
        {
            VirtualMicManager.EnsureIdleHidden();
        }

        if (installVCam && IsWin11() && !IsVCamRegistered() && File.Exists(VCamDllPath))
        {
            var (ok, err) = RegisterVCam();
            if (!ok) errs.Add("Pro Webcam: " + err);
        }

        if (errs.Count == 0)
            return (true, "Gamepad, External Display, Wireless Mic & Pro Webcam components are ready.");
        return (false, string.Join("\n", errs));
    }

    static (bool Ok, string Err) InstallVbCable(HttpClient http)
    {
        var (savedRender, savedCapture) = VirtualMicManager.CaptureCurrentNonVbDefaults();
        string zipPath = Path.Combine(Path.GetTempPath(), $"AllDeck_VBCable_{Environment.ProcessId}.zip");
        try
        {
            Exception? lastEx = null;
            bool downloaded = false;
            foreach (var url in VbCableUrls)
            {
                try
                {
                    using var resp = http.GetAsync(url).GetAwaiter().GetResult();
                    resp.EnsureSuccessStatusCode();
                    using var fs = File.Create(zipPath);
                    resp.Content.CopyToAsync(fs).GetAwaiter().GetResult();
                    downloaded = true;
                    break;
                }
                catch (Exception ex) { lastEx = ex; }
            }
            if (!downloaded) return (false, lastEx?.Message ?? "Failed to download VB-CABLE package.");

            try { if (Directory.Exists(VbCableStageDir)) Directory.Delete(VbCableStageDir, true); } catch { }
            Directory.CreateDirectory(VbCableStageDir);
            ZipFile.ExtractToDirectory(zipPath, VbCableStageDir, overwriteFiles: true);

            string? setupExe = Directory.GetFiles(VbCableStageDir, "VBCABLE_Setup_x64.exe", SearchOption.AllDirectories)
                .FirstOrDefault();
            if (string.IsNullOrEmpty(setupExe))
                return (false, "VBCABLE_Setup_x64.exe not found in driver archive.");

            using (var p = Process.Start(new ProcessStartInfo(setupExe, "-i -h")
            {
                WorkingDirectory = Path.GetDirectoryName(setupExe)!,
                UseShellExecute = false,
                CreateNoWindow = true,
            }))
            {
                if (p == null) return (false, "Failed to start VB-CABLE setup.");
                p.WaitForExit(90_000);
            }

            for (int i = 0; i < 24 && !VirtualMicManager.HasVbCableEndpoints(); i++)
                Thread.Sleep(200);
            Thread.Sleep(350);

            VirtualMicManager.RestoreRealDefaults(savedRender, savedCapture);
            VirtualMicManager.SetVbCableEnabled(false);

            return IsVbCableInstalled() ? (true, "") : (false, "VB-CABLE driver did not register.");
        }
        catch (Exception ex)
        {
            VirtualMicManager.RestoreRealDefaults(savedRender, savedCapture);
            return (false, ex.Message);
        }
        finally
        {
            try { if (File.Exists(zipPath)) File.Delete(zipPath); } catch { }
        }
    }

    static (bool Ok, string Err) InstallViGEm(HttpClient http)
    {
        string tmp = Path.Combine(Path.GetTempPath(), $"ViGEmBus_setup_{Environment.ProcessId}.exe");
        try
        {
            using (var resp = http.GetAsync(ViGEmUrl).GetAwaiter().GetResult())
            {
                resp.EnsureSuccessStatusCode();
                using var fs = File.Create(tmp);
                resp.Content.CopyToAsync(fs).GetAwaiter().GetResult();
            }

            using var p = Process.Start(new ProcessStartInfo(tmp, "/qn /norestart")
            {
                UseShellExecute = false,
                CreateNoWindow = true,
            });
            if (p == null) return (false, "Failed to start ViGEmBus installer.");
            p.WaitForExit(120_000);

            // Beri waktu 1.5 dtk agar layanan driver terdaftar
            for (int i = 0; i < 15 && !IsViGEmInstalled(); i++) Thread.Sleep(150);
            if (IsViGEmInstalled()) return (true, "");
            return (false, $"Installer exited with code {p.ExitCode}.");
        }
        catch (Exception ex)
        {
            return (false, ex.Message);
        }
        finally
        {
            try { if (File.Exists(tmp)) File.Delete(tmp); } catch { }
        }
    }

    static (bool Ok, string Err) InstallVdd(HttpClient http, bool keepSingleMonitorAfter)
    {
        string tmpDir = Path.Combine(Path.GetTempPath(), $"PCRemote_VDD_{Environment.ProcessId}");
        string zipPath = Path.Combine(tmpDir, "vdd.zip");
        try
        {
            Directory.CreateDirectory(tmpDir);
            using (var resp = http.GetAsync(VddZipUrl).GetAwaiter().GetResult())
            {
                resp.EnsureSuccessStatusCode();
                using var fs = File.Create(zipPath);
                resp.Content.CopyToAsync(fs).GetAwaiter().GetResult();
            }

            string extractDir = Path.Combine(tmpDir, "driver");
            ZipFile.ExtractToDirectory(zipPath, extractDir, overwriteFiles: true);

            string? infPath = Directory.GetFiles(extractDir, "MttVDD.inf", SearchOption.AllDirectories).FirstOrDefault();
            if (string.IsNullOrEmpty(infPath))
                return (false, "MttVDD.inf not found in driver archive.");

            // Tulis konfigurasi resolusi HP (20:9 & 16:9 @ 60 Hz) sebelum driver dimuat agar langsung terbaca!
            EnsureVddSettingsXml(overwriteIfMissingOnly: false);

            // Buat node perangkat root Root\MttVDD hanya jika belum ada (anti duplikat!)
            if (!FindMttVddPresent(presentOnly: false))
            {
                if (!CreateRootMttVddNode(out int createErr))
                    return (false, $"Failed to register virtual device node (Win32 {createErr}).");
            }

            // Pasang driver resmi bertanda tangan SignPath/GlobalSign ke node Root\MttVDD
            if (!UpdateDriverForPlugAndPlayDevicesW(IntPtr.Zero, VddHwId, infPath, INSTALLFLAG_FORCE, out _))
            {
                int err = Marshal.GetLastWin32Error();
                // Cadangan: staging via pnputil lalu coba ulang 1x
                RunQuiet("pnputil.exe", $"/add-driver \"{infPath}\" /install", 45_000);
                if (!IsVddInstalled() && !UpdateDriverForPlugAndPlayDevicesW(IntPtr.Zero, VddHwId, infPath, INSTALLFLAG_FORCE, out _))
                    return (false, $"UpdateDriver failed (Win32 {err}).");
            }

            // Tunggu driver UMDF aktif lalu kembalikan ke 1 layar & sembunyikan total MttVDD saat idle
            // sehingga Windows tidak menampilkan Monitor #2 bayangan (0% GPU/RAM saat tidak dipakai)!
            Thread.Sleep(1500);
            if (keepSingleMonitorAfter)
            {
                DisplayManager.EnsureIdleClean(disableDevice: true);
            }

            return IsVddInstalled() ? (true, "") : (false, "Virtual Display device is not active yet.");
        }
        catch (Exception ex)
        {
            return (false, ex.Message);
        }
        finally
        {
            try { if (Directory.Exists(tmpDir)) Directory.Delete(tmpDir, true); } catch { }
        }
    }

    static bool CreateRootMttVddNode(out int lastError)
    {
        lastError = 0;
        Guid cls = GUID_DEVCLASS_DISPLAY;
        IntPtr set = SetupDiCreateDeviceInfoList(ref cls, IntPtr.Zero);
        if (set == IntPtr.Zero || set == INVALID_HANDLE_VALUE)
        {
            lastError = Marshal.GetLastWin32Error();
            return false;
        }
        try
        {
            var data = new SP_DEVINFO_DATA { cbSize = (uint)Marshal.SizeOf<SP_DEVINFO_DATA>() };
            if (!SetupDiCreateDeviceInfoW(set, "DISPLAY", ref cls, "Virtual Display Driver", IntPtr.Zero, DICD_GENERATE_ID, ref data))
            {
                lastError = Marshal.GetLastWin32Error();
                return false;
            }
            byte[] hwBytes = Encoding.Unicode.GetBytes(VddHwId + "\0\0");
            if (!SetupDiSetDeviceRegistryPropertyW(set, ref data, SPDRP_HARDWAREID, hwBytes, (uint)hwBytes.Length))
            {
                lastError = Marshal.GetLastWin32Error();
                return false;
            }
            if (!SetupDiCallClassInstaller(DIF_REGISTERDEVICE, set, ref data))
            {
                lastError = Marshal.GetLastWin32Error();
                return false;
            }
            return true;
        }
        finally
        {
            SetupDiDestroyDeviceInfoList(set);
        }
    }

    static void EnsureVddSettingsXml(bool overwriteIfMissingOnly)
    {
        try
        {
            Directory.CreateDirectory(VddDir);
            string xmlPath = Path.Combine(VddDir, "vdd_settings.xml");
            if (overwriteIfMissingOnly && File.Exists(xmlPath)) return;

            const string xml = """
                <?xml version='1.0' encoding='utf-8'?>
                <vdd_settings>
                    <monitors>
                        <count>1</count>
                    </monitors>
                    <gpu>
                        <friendlyname>default</friendlyname>
                    </gpu>
                    <global>
                        <g_refresh_rate>60</g_refresh_rate>
                    </global>
                    <resolutions>
                        <resolution>
                            <width>2400</width>
                            <height>1080</height>
                            <refresh_rate>60</refresh_rate>
                        </resolution>
                        <resolution>
                            <width>1800</width>
                            <height>810</height>
                            <refresh_rate>60</refresh_rate>
                        </resolution>
                        <resolution>
                            <width>1600</width>
                            <height>720</height>
                            <refresh_rate>60</refresh_rate>
                        </resolution>
                        <resolution>
                            <width>1920</width>
                            <height>864</height>
                            <refresh_rate>60</refresh_rate>
                        </resolution>
                        <resolution>
                            <width>1920</width>
                            <height>1080</height>
                            <refresh_rate>60</refresh_rate>
                        </resolution>
                        <resolution>
                            <width>1280</width>
                            <height>720</height>
                            <refresh_rate>60</refresh_rate>
                        </resolution>
                        <resolution>
                            <width>1440</width>
                            <height>900</height>
                            <refresh_rate>60</refresh_rate>
                        </resolution>
                    </resolutions>
                    <logging>
                        <SendLogsThroughPipe>false</SendLogsThroughPipe>
                        <logging>false</logging>
                        <debuglogging>false</debuglogging>
                    </logging>
                    <colour>
                        <SDR10bit>false</SDR10bit>
                        <HDRPlus>false</HDRPlus>
                        <ColourFormat>RGB</ColourFormat>
                    </colour>
                    <cursor>
                        <HardwareCursor>true</HardwareCursor>
                        <CursorMaxX>128</CursorMaxX>
                        <CursorMaxY>128</CursorMaxY>
                        <AlphaCursorSupport>true</AlphaCursorSupport>
                    </cursor>
                    <iddcx>
                        <D3D12SwapChain>true</D3D12SwapChain>
                        <VirtualI2c>false</VirtualI2c>
                        <StaticDesktopReencodeFrameCount>0</StaticDesktopReencodeFrameCount>
                    </iddcx>
                </vdd_settings>
                """;
            File.WriteAllText(xmlPath, xml, new UTF8Encoding(false));
        }
        catch { }
    }

    /// <summary>
    /// Menghapus driver Virtual Display, ViGEmBus, &amp; VB-CABLE secara menyeluruh tanpa jejak.
    /// Jika onlyOwnedByUs = true (dipakai saat Windows Uninstall), hanya menghapus driver yang memang dipasang oleh AllDeck.
    /// Jika cleanupSystem = true, sekaligus membersihkan Task Scheduler Admin, aturan Firewall, &amp; folder staging ProgramData.
    /// </summary>
    public static (bool Ok, string Message) UninstallDrivers(bool onlyOwnedByUs, bool cleanupSystem = false)
    {
        if (!IsElevated()) return (false, "Administrator privileges are required.");

        var marker = LoadMarker();
        bool removeVdd = !onlyOwnedByUs || marker.VddByUs;
        bool removeVigem = !onlyOwnedByUs || marker.VigemByUs;
        bool removeVbCable = !onlyOwnedByUs || marker.VbCableByUs;

        UnregisterVCam();
        if (removeVbCable)
        {
            UninstallVbCable();
            marker.VbCableByUs = false;
        }
        if (removeVdd)
        {
            UninstallVdd();
            marker.VddByUs = false;
        }
        if (removeVigem)
        {
            UninstallViGEm();
            marker.VigemByUs = false;
        }
        SaveMarker(marker);

        if (cleanupSystem)
        {
            try
            {
                RunQuiet("schtasks.exe", "/Delete /TN \"AllDeckAutoStart\" /F", 15_000);
                RunQuiet("schtasks.exe", "/Delete /TN \"PCRemoteAutoStart\" /F", 15_000);
                RunQuiet("netsh.exe", "advfirewall firewall delete rule name=\"AllDeck TCP\"", 15_000);
                RunQuiet("netsh.exe", "advfirewall firewall delete rule name=\"AllDeck UDP\"", 15_000);
                RunQuiet("netsh.exe", "advfirewall firewall delete rule name=\"PCRemote TCP\"", 15_000);
                RunQuiet("netsh.exe", "advfirewall firewall delete rule name=\"PCRemote UDP\"", 15_000);
                using var k = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Run", true);
                k?.DeleteValue("AllDeck", false);
                k?.DeleteValue("PCRemote", false);
                string progData = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.CommonApplicationData), "AllDeck");
                if (Directory.Exists(progData)) Directory.Delete(progData, true);
            }
            catch { }
        }

        return (true, "Driver cleanup completed.");
    }

    static void UninstallVbCable()
    {
        try
        {
            var (realRender, realCapture) = VirtualMicManager.FindBestRealAudioDevices();
            VirtualMicManager.RestoreRealDefaults(realRender, realCapture);
            VirtualMicManager.SetVbCableEnabled(false);
            Thread.Sleep(200);
        }
        catch { }

        try
        {
            if (Directory.Exists(VbCableStageDir))
            {
                string? setupExe = Directory.GetFiles(VbCableStageDir, "VBCABLE_Setup_x64.exe", SearchOption.AllDirectories)
                    .FirstOrDefault();
                if (!string.IsNullOrEmpty(setupExe))
                {
                    using var p = Process.Start(new ProcessStartInfo(setupExe, "-u -h")
                    {
                        WorkingDirectory = Path.GetDirectoryName(setupExe)!,
                        UseShellExecute = false,
                        CreateNoWindow = true,
                    });
                    p?.WaitForExit(45_000);
                }
            }
        }
        catch { }

        RemoveClassDevicesMatching(GUID_DEVCLASS_AUDIOENDPOINT, "VB-Audio Virtual Cable", "VBAudioVAC");
        RemoveClassDevicesMatching(GUID_DEVCLASS_MEDIA, "VBAudioVAC", "VB-Audio Virtual Cable");

        foreach (var oem in FindPublishedDriverOems("vbaudio_cable", "vbcable"))
            RunQuiet("pnputil.exe", $"/delete-driver {oem} /uninstall /force", 30_000);

        try { if (Directory.Exists(VbCableStageDir)) Directory.Delete(VbCableStageDir, true); } catch { }
        try
        {
            if (FindClassDevicesMatching(GUID_DEVCLASS_MEDIA, presentOnly: false, "VBAudioVAC", "VB-Audio Virtual Cable").Count == 0)
            {
                RunQuiet("sc.exe", "stop VBAudioVACWDM", 10_000);
                RunQuiet("sc.exe", "delete VBAudioVACWDM", 10_000);
            }
        }
        catch { }

        RunQuiet("pnputil.exe", "/scan-devices", 15_000);
    }

    static void UninstallVdd()
    {
        try
        {
            if (Screen.AllScreens.Length > 1)
                DisplayManager.ApplyInternalOnly();
        }
        catch { }

        RemoveClassDevicesMatching(GUID_DEVCLASS_DISPLAY, "MttVDD");

        foreach (var oem in FindPublishedDriverOems("mttvdd.inf"))
        {
            RunQuiet("pnputil.exe", $"/delete-driver {oem} /uninstall /force", 30_000);
        }

        try { if (Directory.Exists(VddDir)) Directory.Delete(VddDir, true); } catch { }
    }

    static void UninstallViGEm()
    {
        // Cari entri uninstall ViGEm Bus Driver di Registry (64-bit & 32-bit view)
        string[] roots =
        {
            @"SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall",
            @"SOFTWARE\WOW6432Node\Microsoft\Windows\CurrentVersion\Uninstall",
        };
        var productGuids = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        var bundleExes = new List<string>();

        foreach (var root in roots)
        {
            try
            {
                using var rk = Registry.LocalMachine.OpenSubKey(root);
                if (rk == null) continue;
                foreach (var sub in rk.GetSubKeyNames())
                {
                    using var sk = rk.OpenSubKey(sub);
                    if (sk == null) continue;
                    string name = sk.GetValue("DisplayName")?.ToString() ?? "";
                    if (!name.Contains("ViGEm", StringComparison.OrdinalIgnoreCase)) continue;

                    string uninst = sk.GetValue("QuietUninstallString")?.ToString()
                                 ?? sk.GetValue("UninstallString")?.ToString() ?? "";

                    var m = Regex.Match(uninst + " " + sub, @"\{[0-9A-Fa-f\-]{36}\}");
                    if (m.Success)
                        productGuids.Add(m.Value);
                    else if (uninst.Contains(".exe", StringComparison.OrdinalIgnoreCase))
                        bundleExes.Add(uninst);
                }
            }
            catch { }
        }

        foreach (var guid in productGuids)
        {
            RunQuiet("msiexec.exe", $"/x {guid} /qn /norestart", 120_000);
        }

        if (IsViGEmInstalled())
        {
            foreach (var raw in bundleExes)
            {
                string exe = raw.Trim();
                if (exe.StartsWith('"'))
                {
                    int end = exe.IndexOf('"', 1);
                    if (end > 1) exe = exe[1..end];
                }
                else
                {
                    int sp = exe.IndexOf(".exe", StringComparison.OrdinalIgnoreCase);
                    if (sp > 0) exe = exe[..(sp + 4)];
                }
                if (File.Exists(exe))
                    RunQuiet(exe, "/uninstall /qn /norestart", 120_000);
            }
        }

        // Bersihkan paket driver store bila masih tertinggal
        if (!IsViGEmInstalled())
        {
            foreach (var oem in FindPublishedDriverOems("vigembus.inf"))
                RunQuiet("pnputil.exe", $"/delete-driver {oem} /uninstall /force", 30_000);
        }
    }

    static List<string> FindPublishedDriverOems(params string[] originalInfNeedles)
    {
        var list = new List<string>();
        try
        {
            using var p = Process.Start(new ProcessStartInfo("pnputil.exe", "/enum-drivers")
            {
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
            });
            if (p == null) return list;
            string output = p.StandardOutput.ReadToEnd();
            p.WaitForExit(15_000);

            string? curOem = null;
            foreach (var rawLine in output.Split('\n'))
            {
                string line = rawLine.Trim();
                if (line.Length == 0) { curOem = null; continue; }
                var mOem = Regex.Match(line, @"\b(oem\d+\.inf)\b", RegexOptions.IgnoreCase);
                if (mOem.Success && curOem == null)
                {
                    curOem = mOem.Groups[1].Value;
                    continue;
                }
                if (curOem != null && originalInfNeedles.Any(n => line.Contains(n, StringComparison.OrdinalIgnoreCase)))
                {
                    if (!list.Contains(curOem, StringComparer.OrdinalIgnoreCase))
                        list.Add(curOem);
                    curOem = null;
                }
            }
        }
        catch { }
        return list;
    }

    static int RunQuiet(string exe, string args, int timeoutMs)
    {
        try
        {
            using var p = Process.Start(new ProcessStartInfo(exe, args)
            {
                UseShellExecute = false,
                CreateNoWindow = true,
            });
            if (p == null) return -1;
            p.WaitForExit(timeoutMs);
            return p.ExitCode;
        }
        catch { return -1; }
    }
}
