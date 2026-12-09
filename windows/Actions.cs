using System.Collections;
using System.Diagnostics;
using System.Drawing.Imaging;
using System.Management;
using System.Runtime.InteropServices;
using System.Text.Json;
using Windows.Devices.Radios;
using static PCRemote.Native;

namespace PCRemote;

static class J
{
    public static string? Str(JsonElement e, string n) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(n, out var v) && v.ValueKind == JsonValueKind.String ? v.GetString() : null;

    public static int Int(JsonElement e, string n, int d = 0) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(n, out var v) && v.ValueKind == JsonValueKind.Number
            ? (v.TryGetInt32(out var i) ? i : (int)Math.Round(v.GetDouble())) : d;

    public static double Dbl(JsonElement e, string n, double d = 0) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(n, out var v) && v.ValueKind == JsonValueKind.Number ? v.GetDouble() : d;

    public static bool Bool(JsonElement e, string n) =>
        e.ValueKind == JsonValueKind.Object && e.TryGetProperty(n, out var v) && v.ValueKind == JsonValueKind.True;

    public static List<string> StrList(JsonElement e, string n)
    {
        var l = new List<string>();
        if (e.ValueKind == JsonValueKind.Object && e.TryGetProperty(n, out var a) && a.ValueKind == JsonValueKind.Array)
            foreach (var x in a.EnumerateArray())
                if (x.ValueKind == JsonValueKind.String && x.GetString() is { } s) l.Add(s);
        return l;
    }
}

static class Power
{
    static readonly object Gate = new();
    static CancellationTokenSource? timerCts;
    static string timerAction = "";
    static long timerEndTick;

    public static void Do(string action)
    {
        switch (action)
        {
            case "lock": Native.LockWorkStation(); break;
            case "sleep": Native.SetSuspendState(false, true, false); break;
            case "shutdown": Run("/s /t 3"); break;
            case "restart": Run("/r /t 3"); break;
        }
    }

    public static (string Action, int RemSec) Status()
    {
        lock (Gate)
        {
            if (timerCts == null || string.IsNullOrEmpty(timerAction)) return ("", 0);
            long remMs = timerEndTick - Environment.TickCount64;
            if (remMs <= 0) return ("", 0);
            return (timerAction, (int)Math.Ceiling(remMs / 1000.0));
        }
    }

    public static void Schedule(string action, int minutes, Action? onChanged = null)
    {
        CancellationTokenSource? cts = null;
        CancellationTokenSource? prev = null;
        lock (Gate)
        {
            prev = timerCts;
            timerCts = null;
            if (minutes <= 0 || action is not ("sleep" or "shutdown" or "restart" or "lock"))
            {
                timerAction = "";
                timerEndTick = 0;
            }
            else
            {
                minutes = Math.Clamp(minutes, 1, 720);
                cts = new CancellationTokenSource();
                timerCts = cts;
                timerAction = action;
                timerEndTick = Environment.TickCount64 + minutes * 60_000L;
            }
        }
        try { prev?.Cancel(); } catch { }
        onChanged?.Invoke();
        if (cts == null) return;

        var token = cts.Token;
        _ = Task.Run(async () =>
        {
            try
            {
                await Task.Delay(TimeSpan.FromMinutes(minutes), token);
                lock (Gate)
                {
                    if (timerCts == cts)
                    {
                        timerCts = null;
                        timerAction = "";
                        timerEndTick = 0;
                    }
                }
                onChanged?.Invoke();
                Do(action);
            }
            catch (OperationCanceledException) { }
            finally
            {
                try { cts.Dispose(); } catch { }
            }
        });
    }

    static void Run(string args) =>
        Process.Start(new ProcessStartInfo("shutdown.exe", args) { UseShellExecute = false, CreateNoWindow = true });
}

record AppEntry(string Id, string Name, string Icon);

static class Launcher
{
    static List<AppEntry>? cache;
    static DateTime cachedAt;
    static readonly object Gate = new();
    static readonly Dictionary<string, string> IconCache = new();
    static Guid ImageFactoryGuid = new("bcc18b79-ba16-442f-80c4-8a59c30c463b");

    static string ExtractIconBase64(string id)
    {
        if (IconCache.TryGetValue(id, out var cached)) return cached;
        string b64 = "";
        IShellItemImageFactory? factory = null;
        IntPtr hbmp = IntPtr.Zero;
        try
        {
            string parsePath = (File.Exists(id) || Directory.Exists(id)) ? id : @"shell:AppsFolder\" + id;
            int hr = SHCreateItemFromParsingName(parsePath, IntPtr.Zero, ref ImageFactoryGuid, out factory);
            if (hr == 0 && factory != null)
            {
                // 0x4 = SIIGBF_ICONONLY
                if (factory.GetImage(new SIZE { cx = 44, cy = 44 }, 0x4, out hbmp) == 0 && hbmp != IntPtr.Zero)
                {
                    b64 = HBitmapToPngBase64(hbmp);
                }
            }
        }
        catch { }
        finally
        {
            if (hbmp != IntPtr.Zero) DeleteObject(hbmp);
            if (factory != null && Marshal.IsComObject(factory)) Marshal.ReleaseComObject(factory);
        }
        if (IconCache.Count < 400) IconCache[id] = b64;
        return b64;
    }

    static string HBitmapToPngBase64(IntPtr hbmp)
    {
        try
        {
            if (GetObject(hbmp, Marshal.SizeOf<BITMAP>(), out var bm) > 0 &&
                bm.bmBitsPixel == 32 && bm.bmWidth > 0 && bm.bmHeight > 0 && bm.bmWidth <= 256 && bm.bmHeight <= 256)
            {
                int size = bm.bmWidthBytes * bm.bmHeight;
                var raw = new byte[size];
                if (GetBitmapBits(hbmp, size, raw) > 0)
                {
                    using var bmp = new Bitmap(bm.bmWidth, bm.bmHeight, PixelFormat.Format32bppArgb);
                    var rect = new Rectangle(0, 0, bm.bmWidth, bm.bmHeight);
                    var data = bmp.LockBits(rect, ImageLockMode.WriteOnly, PixelFormat.Format32bppArgb);
                    try
                    {
                        for (int y = 0; y < bm.bmHeight; y++)
                            Marshal.Copy(raw, y * bm.bmWidthBytes, data.Scan0 + y * data.Stride, Math.Min(bm.bmWidthBytes, data.Stride));
                    }
                    finally { bmp.UnlockBits(data); }
                    using var ms = new MemoryStream();
                    bmp.Save(ms, ImageFormat.Png);
                    return Convert.ToBase64String(ms.ToArray());
                }
            }
            using var fallback = Image.FromHbitmap(hbmp);
            using var ms2 = new MemoryStream();
            fallback.Save(ms2, ImageFormat.Png);
            return Convert.ToBase64String(ms2.ToArray());
        }
        catch { return ""; }
    }

    /// <summary>Daftar semua aplikasi (desktop + Store) seperti di menu Start, via shell:AppsFolder beserta ikon asli.</summary>
    public static List<AppEntry> Scan(bool force)
    {
        lock (Gate)
        {
            if (!force && cache != null && DateTime.UtcNow - cachedAt < TimeSpan.FromMinutes(2)) return cache;
            var list = new List<AppEntry>();
            var t = new Thread(() =>
            {
                try
                {
                    var type = Type.GetTypeFromProgID("Shell.Application")!;
                    dynamic shell = Activator.CreateInstance(type)!;
                    dynamic folder = shell.NameSpace("shell:AppsFolder");
                    dynamic items = folder.Items();
                    int n = items.Count;
                    var seen = new HashSet<string>();
                    for (int i = 0; i < n; i++)
                    {
                        try
                        {
                            dynamic it = items.Item(i);
                            string name = it.Name;
                            string path = it.Path;
                            if (!string.IsNullOrWhiteSpace(name) && !string.IsNullOrWhiteSpace(path) && seen.Add(path))
                                list.Add(new AppEntry(path, name, ExtractIconBase64(path)));
                        }
                        catch { }
                    }
                }
                catch { }
            });
            t.SetApartmentState(ApartmentState.STA);
            t.IsBackground = true;
            t.Start();
            t.Join(20000);
            cache = list.OrderBy(a => a.Name, StringComparer.OrdinalIgnoreCase).ToList();
            cachedAt = DateTime.UtcNow;
            return cache;
        }
    }

    public static void Launch(string id)
    {
        if (string.IsNullOrWhiteSpace(id) || id.Length > 1024 || id.Contains('"') || id.Contains('\n')) return;
        if (File.Exists(id) || Directory.Exists(id))
            Process.Start(new ProcessStartInfo(id) { UseShellExecute = true });
        else
            Process.Start(new ProcessStartInfo("explorer.exe", "shell:AppsFolder\\" + id) { UseShellExecute = false, CreateNoWindow = true });
    }

    public static void Url(string url)
    {
        if (Uri.TryCreate(url, UriKind.Absolute, out var u) && (u.Scheme == Uri.UriSchemeHttp || u.Scheme == Uri.UriSchemeHttps))
            Process.Start(new ProcessStartInfo(u.AbsoluteUri) { UseShellExecute = true });
    }
    public static void Cmd(string cmd)
    {
        if (string.IsNullOrWhiteSpace(cmd) || cmd.Length > 1024) return;
        Process.Start(new ProcessStartInfo("cmd.exe", "/c " + cmd) { UseShellExecute = false, CreateNoWindow = true });
    }
}

record MacroState(bool Running, string Id, string Name, int Step, int TotalSteps, int Loop, int TotalLoops, string Label);

/// <summary>Menjalankan macro (rangkaian langkah + jeda + pengulangan) di sisi PC supaya tetap jalan walau HP terputus.</summary>
sealed class MacroRunner
{
    CancellationTokenSource? cts;

    public void Cancel()
    {
        var prev = Interlocked.Exchange(ref cts, null);
        if (prev != null)
        {
            try { prev.Cancel(); } catch { }
        }
        Soundboard.StopAll();
    }

    static string StepDesc(JsonElement s)
    {
        var k = J.Str(s, "k") ?? "";
        return k switch
        {
            "launch" => "Membuka " + (J.Str(s, "name") is { Length: > 0 } n ? n : "aplikasi"),
            "url" => "Membuka URL",
            "cmd" => "Menjalankan perintah",
            "key" => "Menekan pintasan",
            "text" => "Mengetik teks",
            "sys" => "Kontrol sistem",
            "sound" => "Memutar " + (J.Str(s, "name") is { Length: > 0 } sn ? sn : "suara"),
            "delay" => $"Jeda {Math.Clamp(J.Int(s, "ms"), 0, 60000)} ms",
            _ => "Menjalankan langkah",
        };
    }

    public void Run(string id, string name, JsonElement steps, int repeat, Action<MacroState> onProgress, Action<string> onError)
    {
        if (steps.ValueKind != JsonValueKind.Array) return;
        var list = new List<JsonElement>();
        foreach (var e in steps.EnumerateArray())
        {
            if (list.Count >= 50) break;
            list.Add(e.Clone());   // wajib Clone: JsonDocument asal akan di-dispose
        }
        if (list.Count == 0) return;
        repeat = Math.Clamp(repeat, 1, 50);

        var local = new CancellationTokenSource();
        var prev = Interlocked.Exchange(ref cts, local);
        if (prev != null)
        {
            try { prev.Cancel(); } catch { }
        }
        var ct = local.Token;

        _ = Task.Run(async () =>
        {
            try
            {
                for (int r = 0; r < repeat; r++)
                {
                    for (int i = 0; i < list.Count; i++)
                    {
                        ct.ThrowIfCancellationRequested();
                        var s = list[i];
                        onProgress(new MacroState(true, id, name, i + 1, list.Count, r + 1, repeat, StepDesc(s)));
                        var k = J.Str(s, "k");
                        switch (k)
                        {
                            case "launch": Launcher.Launch(J.Str(s, "v") ?? ""); break;
                            case "url": Launcher.Url(J.Str(s, "v") ?? ""); break;
                            case "cmd": Launcher.Cmd(J.Str(s, "v") ?? ""); break;
                            case "key": Input.Combo(J.StrList(s, "mods"), J.Str(s, "key")); break;
                            case "text":
                                Input.Type(0, J.Str(s, "v"));
                                if (J.Str(s, "key") == "enter")
                                {
                                    await Task.Delay(60, ct);
                                    Input.Combo(null, "Enter");
                                }
                                break;
                            case "sys":
                                ExecSysStep(J.Str(s, "v") ?? "", J.Int(s, "ms", 50));
                                break;
                            case "sound":
                            {
                                var (ok, err) = Soundboard.Play(J.Str(s, "v") ?? "", J.Int(s, "ms", 100), J.Str(s, "name"));
                                if (!ok && err != null) onError(err);
                                break;
                            }
                            case "delay": await Task.Delay(Math.Clamp(J.Int(s, "ms"), 0, 60000), ct); break;
                        }
                        if (k != "delay") await Task.Delay(150, ct);
                    }
                }
            }
            catch (OperationCanceledException) { }
            catch (Exception ex) { onError("Macro gagal: " + ex.Message); }
            finally
            {
                if (Interlocked.CompareExchange(ref cts, null, local) == local)
                    onProgress(new MacroState(false, "", "", 0, 0, 0, 0, ""));
                try { local.Dispose(); } catch { }
            }
        });
    }

    static void ExecSysStep(string act, int val)
    {
        switch (act)
        {
            case "playpause": Input.Combo(null, "MediaPlayPause"); break;
            case "next": Input.Combo(null, "MediaNext"); break;
            case "prev": Input.Combo(null, "MediaPrev"); break;
            case "mute": AudioController.ToggleMute(); break;
            case "mic_toggle": AudioController.ToggleMic(); break;
            case "vol_set": AudioController.SetVolume(val); break;
            case "bright_set": SystemControl.QueueBrightness(val); break;
            case "win_switch": WindowControl.Switch(false); break;
            case "desktop": Input.Combo(new[] { "win" }, "D"); break;
            case "lock": Power.Do("lock"); break;
            case "sleep": Power.Do("sleep"); break;
        }
    }
}

record ActiveApp(string Proc, string Title);

/// <summary>Berpindah jendela (pengganti Alt+Tab yang tidak diblokir UIPI) & deteksi aplikasi aktif untuk Apps Deck.</summary>
static class WindowControl
{
    static readonly object Gate = new();
    static List<IntPtr> cycle = new();
    static int cycleIdx;
    static long lastSwitch;
    static uint lastPid;
    static string lastProc = "";

    static bool IsAltTabWindow(IntPtr h, IntPtr shell)
    {
        if (h == IntPtr.Zero || h == shell) return false;
        if (!IsWindowVisible(h) || !IsWindowEnabled(h)) return false;
        if (GetWindowTextLengthW(h) <= 0) return false;

        int ex = GetWindowLongW(h, GWL_EXSTYLE);
        if ((ex & WS_EX_TOOLWINDOW) != 0 || (ex & WS_EX_NOACTIVATE) != 0) return false;
        if ((ex & WS_EX_APPWINDOW) == 0 && GetWindow(h, GW_OWNER) != IntPtr.Zero) return false;

        if (DwmGetWindowAttribute(h, DWMWA_CLOAKED, out int cloaked, sizeof(int)) == 0 && cloaked != 0)
            return false;

        return true;
    }

    static List<IntPtr> ListWindows()
    {
        var list = new List<IntPtr>();
        var shell = GetShellWindow();
        EnumWindows((h, _) =>
        {
            if (IsAltTabWindow(h, shell)) list.Add(h);
            return true;
        }, IntPtr.Zero);
        return list;
    }

    static IntPtr ActiveRoot()
    {
        var fg = GetForegroundWindow();
        if (fg == IntPtr.Zero) return IntPtr.Zero;
        var root = GetAncestor(fg, GA_ROOT);
        return root != IntPtr.Zero ? root : fg;
    }

    static void BringToFront(IntPtr target)
    {
        if (target == IntPtr.Zero) return;
        if (IsIconic(target)) ShowWindow(target, SW_RESTORE);

        var fg = GetForegroundWindow();
        if (fg == target) return;

        uint curTid = GetCurrentThreadId();
        uint fgTid = fg != IntPtr.Zero ? GetWindowThreadProcessId(fg, out _) : 0;
        uint tgtTid = GetWindowThreadProcessId(target, out _);
        bool attFg = false, attTgt = false;

        try
        {
            if (fgTid != 0 && fgTid != curTid) attFg = AttachThreadInput(curTid, fgTid, true);
            if (tgtTid != 0 && tgtTid != curTid && tgtTid != fgTid) attTgt = AttachThreadInput(curTid, tgtTid, true);
            SetForegroundWindow(target);
            SwitchToThisWindow(target, true);
        }
        finally
        {
            if (attTgt) AttachThreadInput(curTid, tgtTid, false);
            if (attFg) AttachThreadInput(curTid, fgTid, false);
        }
    }

    public static void Switch(bool reverse = false)
    {
        IntPtr target = IntPtr.Zero;
        lock (Gate)
        {
            long now = Environment.TickCount64;
            var fg = ActiveRoot();

            if (now - lastSwitch > 2500 || cycle.Count < 2)
            {
                cycle = ListWindows();
                int idx = cycle.IndexOf(fg);
                cycleIdx = idx >= 0 ? idx : 0;
            }
            else
            {
                cycle.RemoveAll(h => !IsWindow(h));
                if (cycle.Count < 2)
                {
                    cycle = ListWindows();
                    int idx = cycle.IndexOf(fg);
                    cycleIdx = idx >= 0 ? idx : 0;
                }
            }

            if (cycle.Count == 0) return;
            if (cycle.Count == 1)
            {
                target = cycle[0];
            }
            else
            {
                int step = reverse ? -1 : 1;
                cycleIdx = (cycleIdx + step + cycle.Count) % cycle.Count;
                if (cycle[cycleIdx] == fg)
                    cycleIdx = (cycleIdx + step + cycle.Count) % cycle.Count;
                target = cycle[cycleIdx];
            }
            lastSwitch = now;
        }
        BringToFront(target);
    }

    public static ActiveApp GetActiveApp()
    {
        try
        {
            var hwnd = ActiveRoot();
            if (hwnd == IntPtr.Zero || hwnd == GetShellWindow()) return new ActiveApp("", "");

            var sb = new System.Text.StringBuilder(256);
            int len = GetWindowTextW(hwnd, sb, sb.Capacity);
            string title = len > 0 ? sb.ToString() : "";

            GetWindowThreadProcessId(hwnd, out uint pid);
            if (pid == 0) return new ActiveApp("", title);

            string proc;
            lock (Gate)
            {
                if (pid == lastPid && lastProc.Length > 0)
                {
                    proc = lastProc;
                }
                else
                {
                    try
                    {
                        using var p = Process.GetProcessById((int)pid);
                        proc = (p.ProcessName ?? "").ToLowerInvariant();
                    }
                    catch { proc = ""; }
                    lastPid = pid;
                    lastProc = proc;
                }
            }
            if (proc is "progman" or "workerw" || (proc == "explorer" && (title.Length == 0 || title == "Program Manager")))
                return new ActiveApp("", "");
            return new ActiveApp(proc, title);
        }
        catch { return new ActiveApp("", ""); }
    }
}

record SysSnap(string Wifi, string Bt, int Brightness, string TimerAction, int TimerSec);

/// <summary>Kontrol Wi-Fi, Bluetooth (WinRT Radio API) & kecerahan layar (WMI laptop + DDC/CI monitor eksternal + Gamma fallback).</summary>
static class SystemControl
{
    static readonly object BrightGate = new();
    static int pendingBrightness = -1;
    static bool brightRunning;
    static int wmiState;        // 0 = belum dicek, 1 = tersedia, -1 = tidak tersedia
    static long wmiCheckedAt;
    static volatile int softBrightness = 100;

    public static async Task<SysSnap> SnapshotAsync()
    {
        string wifi = "none", bt = "none";
        try
        {
            var access = await Radio.RequestAccessAsync();
            if (access == RadioAccessStatus.Allowed)
            {
                var radios = await Radio.GetRadiosAsync();
                bool hasW = false, wOn = false, hasB = false, bOn = false;
                foreach (var r in radios)
                {
                    if (r.Kind == RadioKind.WiFi) { hasW = true; if (r.State == RadioState.On) wOn = true; }
                    else if (r.Kind == RadioKind.Bluetooth) { hasB = true; if (r.State == RadioState.On) bOn = true; }
                }
                if (hasW) wifi = wOn ? "on" : "off";
                if (hasB) bt = bOn ? "on" : "off";
            }
        }
        catch { }

        int brightness = await Task.Run(GetBrightness);
        var (tAct, tSec) = Power.Status();
        return new SysSnap(wifi, bt, brightness, tAct, tSec);
    }

    public static Task<(bool Ok, string? Err)> ToggleWifiAsync() => ToggleRadioAsync(RadioKind.WiFi, "Wi-Fi");
    public static Task<(bool Ok, string? Err)> ToggleBluetoothAsync() => ToggleRadioAsync(RadioKind.Bluetooth, "Bluetooth");

    static async Task<(bool Ok, string? Err)> ToggleRadioAsync(RadioKind kind, string label)
    {
        try
        {
            var access = await Radio.RequestAccessAsync();
            if (access != RadioAccessStatus.Allowed)
                return (false, $"Izin mengubah {label} ditolak Windows");

            var radios = await Radio.GetRadiosAsync();
            var list = new List<Radio>();
            foreach (var r in radios)
                if (r.Kind == kind) list.Add(r);

            if (list.Count == 0)
                return (false, $"{label} tidak tersedia di PC");

            bool anyOn = list.Any(r => r.State == RadioState.On);
            var target = anyOn ? RadioState.Off : RadioState.On;
            bool ok = false;
            foreach (var r in list)
            {
                var st = await r.SetStateAsync(target);
                if (st == RadioAccessStatus.Allowed) ok = true;
            }
            if (!ok) return (false, $"Gagal mengubah status {label}");
            await Task.Delay(250);
            return (true, null);
        }
        catch (Exception ex)
        {
            return (false, $"Gagal mengubah {label}: {ex.Message}");
        }
    }

    // ---- Kecerahan layar (WMI + DDC/CI dengan antrean tunggal agar slider mulus) ----
    public static void QueueBrightness(int pct)
    {
        pct = Math.Clamp(pct, 0, 100);
        lock (BrightGate)
        {
            pendingBrightness = pct;
            if (brightRunning) return;
            brightRunning = true;
        }
        _ = Task.Run(() =>
        {
            while (true)
            {
                int target;
                lock (BrightGate)
                {
                    target = pendingBrightness;
                    pendingBrightness = -1;
                    if (target < 0) { brightRunning = false; return; }
                }
                ApplyBrightness(target);
            }
        });
    }

    static bool WmiAllowed() =>
        Volatile.Read(ref wmiState) != -1 || Environment.TickCount64 - Volatile.Read(ref wmiCheckedAt) > 30_000;

    static void SetWmiState(bool ok)
    {
        Volatile.Write(ref wmiState, ok ? 1 : -1);
        Volatile.Write(ref wmiCheckedAt, Environment.TickCount64);
    }

    static int GetBrightness()
    {
        if (WmiAllowed() && TryGetWmiBrightness(out int w)) return w;
        if (TryGetDdcBrightness(out int d)) return d;
        return softBrightness;
    }

    static void ApplyBrightness(int pct)
    {
        softBrightness = pct;
        if (WmiAllowed() && TrySetWmiBrightness(pct)) return;
        if (TrySetDdcBrightness(pct)) return;
        TrySetGammaBrightness(pct);
    }

    static bool TryGetWmiBrightness(out int value)
    {
        value = -1;
        try
        {
            using var searcher = new ManagementObjectSearcher(@"root\wmi", "SELECT CurrentBrightness FROM WmiMonitorBrightness");
            using var col = searcher.Get();
            foreach (ManagementObject m in col)
            {
                using (m)
                {
                    value = Math.Clamp(Convert.ToInt32(m["CurrentBrightness"]), 0, 100);
                    SetWmiState(true);
                    return true;
                }
            }
        }
        catch { }

        object? locObj = null, svcObj = null, itemsObj = null;
        try
        {
            var t = Type.GetTypeFromProgID("WbemScripting.SWbemLocator");
            if (t == null) { SetWmiState(false); return false; }
            locObj = Activator.CreateInstance(t);
            if (locObj == null) { SetWmiState(false); return false; }
            dynamic loc = locObj;
            svcObj = loc.ConnectServer(".", @"root\wmi");
            if (svcObj == null) { SetWmiState(false); return false; }
            dynamic svc = svcObj;
            itemsObj = svc.ExecQuery("SELECT CurrentBrightness FROM WmiMonitorBrightness");
            dynamic items = itemsObj;
            int count = items.Count;
            for (int i = 0; i < count; i++)
            {
                object? raw = null;
                try
                {
                    raw = items.ItemIndex(i);
                    if (raw == null) continue;
                    dynamic item = raw;
                    value = Math.Clamp(Convert.ToInt32(item.CurrentBrightness), 0, 100);
                    SetWmiState(true);
                    return true;
                }
                finally
                {
                    if (raw != null && Marshal.IsComObject(raw)) Marshal.ReleaseComObject(raw);
                }
            }
            SetWmiState(false);
            return false;
        }
        catch
        {
            SetWmiState(false);
            return false;
        }
        finally
        {
            if (itemsObj != null && Marshal.IsComObject(itemsObj)) Marshal.ReleaseComObject(itemsObj);
            if (svcObj != null && Marshal.IsComObject(svcObj)) Marshal.ReleaseComObject(svcObj);
            if (locObj != null && Marshal.IsComObject(locObj)) Marshal.ReleaseComObject(locObj);
        }
    }

    static bool TrySetWmiBrightness(int pct)
    {
        try
        {
            using var searcher = new ManagementObjectSearcher(@"root\wmi", "SELECT * FROM WmiMonitorBrightnessMethods");
            using var col = searcher.Get();
            bool any = false;
            foreach (ManagementObject m in col)
            {
                using (m)
                {
                    m.InvokeMethod("WmiSetBrightness", new object[] { (uint)0, (byte)pct });
                    any = true;
                }
            }
            if (any) { SetWmiState(true); return true; }
        }
        catch { }

        object? locObj = null, svcObj = null, itemsObj = null;
        try
        {
            var t = Type.GetTypeFromProgID("WbemScripting.SWbemLocator");
            if (t == null) { SetWmiState(false); return false; }
            locObj = Activator.CreateInstance(t);
            if (locObj == null) { SetWmiState(false); return false; }
            dynamic loc = locObj;
            svcObj = loc.ConnectServer(".", @"root\wmi");
            if (svcObj == null) { SetWmiState(false); return false; }
            dynamic svc = svcObj;
            itemsObj = svc.ExecQuery("SELECT * FROM WmiMonitorBrightnessMethods");
            dynamic items = itemsObj;
            int count = items.Count;
            bool any = false;
            for (int i = 0; i < count; i++)
            {
                object? raw = null;
                try
                {
                    raw = items.ItemIndex(i);
                    if (raw == null) continue;
                    dynamic item = raw;
                    item.WmiSetBrightness(0, pct);
                    any = true;
                }
                finally
                {
                    if (raw != null && Marshal.IsComObject(raw)) Marshal.ReleaseComObject(raw);
                }
            }
            SetWmiState(any);
            return any;
        }
        catch
        {
            SetWmiState(false);
            return false;
        }
        finally
        {
            if (itemsObj != null && Marshal.IsComObject(itemsObj)) Marshal.ReleaseComObject(itemsObj);
            if (svcObj != null && Marshal.IsComObject(svcObj)) Marshal.ReleaseComObject(svcObj);
            if (locObj != null && Marshal.IsComObject(locObj)) Marshal.ReleaseComObject(locObj);
        }
    }

    static bool TryGetDdcBrightness(out int value)
    {
        int found = -1;
        try
        {
            EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, (hMon, _, _, _) =>
            {
                if (!GetNumberOfPhysicalMonitorsFromHMONITOR(hMon, out uint n) || n == 0) return true;
                var arr = new PHYSICAL_MONITOR[n];
                if (!GetPhysicalMonitorsFromHMONITOR(hMon, n, arr)) return true;
                try
                {
                    foreach (var pm in arr)
                    {
                        if (GetVCPFeatureAndVCPFeatureReply(pm.hPhysicalMonitor, 0x10, IntPtr.Zero, out uint cur, out uint max) && max > 0)
                        {
                            found = Math.Clamp((int)Math.Round(cur * 100.0 / max), 0, 100);
                            return false;
                        }
                        if (GetMonitorBrightness(pm.hPhysicalMonitor, out uint min, out uint curB, out uint maxB) && maxB > min)
                        {
                            found = Math.Clamp((int)Math.Round((curB - min) * 100.0 / (maxB - min)), 0, 100);
                            return false;
                        }
                    }
                }
                finally { DestroyPhysicalMonitors(n, arr); }
                return true;
            }, IntPtr.Zero);
        }
        catch { }
        value = found;
        return found >= 0;
    }

    static bool TrySetDdcBrightness(int pct)
    {
        bool any = false;
        try
        {
            EnumDisplayMonitors(IntPtr.Zero, IntPtr.Zero, (hMon, _, _, _) =>
            {
                if (!GetNumberOfPhysicalMonitorsFromHMONITOR(hMon, out uint n) || n == 0) return true;
                var arr = new PHYSICAL_MONITOR[n];
                if (!GetPhysicalMonitorsFromHMONITOR(hMon, n, arr)) return true;
                try
                {
                    foreach (var pm in arr)
                    {
                        if (GetVCPFeatureAndVCPFeatureReply(pm.hPhysicalMonitor, 0x10, IntPtr.Zero, out _, out uint max) && max > 0)
                        {
                            uint v = (uint)Math.Round(max * (pct / 100.0));
                            if (SetVCPFeature(pm.hPhysicalMonitor, 0x10, v)) { any = true; continue; }
                        }
                        if (GetMonitorBrightness(pm.hPhysicalMonitor, out uint min, out _, out uint maxB) && maxB > min)
                        {
                            uint v = min + (uint)Math.Round((maxB - min) * (pct / 100.0));
                            if (SetMonitorBrightness(pm.hPhysicalMonitor, v)) any = true;
                        }
                    }
                }
                finally { DestroyPhysicalMonitors(n, arr); }
                return true;
            }, IntPtr.Zero);
        }
        catch { }
        return any;
    }

    static void TrySetGammaBrightness(int pct)
    {
        IntPtr hdc = GetDC(IntPtr.Zero);
        if (hdc == IntPtr.Zero) return;
        try
        {
            double factor = 0.50 + 0.50 * (Math.Clamp(pct, 0, 100) / 100.0);
            var ramp = new RAMP
            {
                Red = new ushort[256],
                Green = new ushort[256],
                Blue = new ushort[256],
            };
            for (int i = 0; i < 256; i++)
            {
                ushort val = (ushort)Math.Clamp((int)Math.Round(i * 257.0 * factor), 0, 65535);
                ramp.Red[i] = val;
                ramp.Green[i] = val;
                ramp.Blue[i] = val;
            }
            SetDeviceGammaRamp(hdc, ref ramp);
        }
        catch { }
        finally { ReleaseDC(IntPtr.Zero, hdc); }
    }
}
