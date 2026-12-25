using System.Collections;
using System.Diagnostics;
using System.Drawing.Imaging;
using System.Net.Http;
using System.Runtime.InteropServices;
using System.Text;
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
    static DateTimeOffset timerEndUtc = DateTimeOffset.MinValue;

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
            if (timerCts == null || string.IsNullOrEmpty(timerAction) || timerEndUtc == DateTimeOffset.MinValue)
                return ("", 0);
            double remSec = (timerEndUtc - DateTimeOffset.UtcNow).TotalSeconds;
            if (remSec <= 0) return ("", 0);
            return (timerAction, (int)Math.Ceiling(remSec));
        }
    }

    public static void Schedule(string action, int minutes, Action? onChanged = null)
    {
        CancellationTokenSource? cts = null;
        CancellationTokenSource? prev = null;
        DateTimeOffset targetUtc = DateTimeOffset.MinValue;
        lock (Gate)
        {
            prev = timerCts;
            timerCts = null;
            if (minutes <= 0 || action is not ("sleep" or "shutdown" or "restart" or "lock"))
            {
                timerAction = "";
                timerEndUtc = DateTimeOffset.MinValue;
            }
            else
            {
                minutes = Math.Clamp(minutes, 1, 720);
                cts = new CancellationTokenSource();
                targetUtc = DateTimeOffset.UtcNow.AddMinutes(minutes);
                timerCts = cts;
                timerAction = action;
                timerEndUtc = targetUtc;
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
                // Gunakan jam dinding UTC (wall-clock) dengan polling 1 detik agar tidak meleset jika laptop sempat Sleep
                while (!token.IsCancellationRequested)
                {
                    var rem = targetUtc - DateTimeOffset.UtcNow;
                    if (rem <= TimeSpan.Zero) break;
                    int sliceMs = (int)Math.Min(1000, Math.Max(50, rem.TotalMilliseconds));
                    await Task.Delay(sliceMs, token);
                }
                token.ThrowIfCancellationRequested();
                bool fire = false;
                lock (Gate)
                {
                    if (timerCts == cts)
                    {
                        timerCts = null;
                        timerAction = "";
                        timerEndUtc = DateTimeOffset.MinValue;
                        fire = true;
                    }
                }
                if (fire)
                {
                    onChanged?.Invoke();
                    Do(action);
                }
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

    internal static string ExtractPathIconBase64(string filePath)
    {
        if (string.IsNullOrWhiteSpace(filePath)) return "";
        IShellItemImageFactory? factory = null;
        IntPtr hbmp = IntPtr.Zero;
        try
        {
            int hr = SHCreateItemFromParsingName(filePath, IntPtr.Zero, ref ImageFactoryGuid, out factory);
            if (hr == 0 && factory != null)
            {
                // 0x4 = SIIGBF_ICONONLY
                if (factory.GetImage(new SIZE { cx = 44, cy = 44 }, 0x4, out hbmp) == 0 && hbmp != IntPtr.Zero)
                    return HBitmapToPngBase64(hbmp);
            }
        }
        catch { }
        finally
        {
            if (hbmp != IntPtr.Zero) DeleteObject(hbmp);
            if (factory != null && Marshal.IsComObject(factory)) Marshal.ReleaseComObject(factory);
        }
        return "";
    }

    static string ExtractIconBase64(string id)
    {
        if (IconCache.TryGetValue(id, out var cached)) return cached;
        string parsePath = (File.Exists(id) || Directory.Exists(id)) ? id : @"shell:AppsFolder\" + id;
        string b64 = ExtractPathIconBase64(parsePath);
        if (IconCache.Count < 400) IconCache[id] = b64;
        return b64;
    }

    internal static string HBitmapToPngBase64(IntPtr hbmp)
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

    /// <summary>Bebaskan cache daftar aplikasi &amp; ikon Base64 saat idle agar tidak menahan 5–15 MB di RAM permanen.</summary>
    public static void TrimCache()
    {
        lock (Gate)
        {
            cache = null;
            cachedAt = DateTime.MinValue;
            IconCache.Clear();
        }
        WindowControl.TrimLiveIconCache();
    }

    /// <summary>Daftar semua aplikasi (desktop + Store) seperti di menu Start, via shell:AppsFolder beserta ikon asli.</summary>
    public static List<AppEntry> Scan(bool force)
    {
        lock (Gate)
        {
            if (force) IconCache.Clear();
            if (!force && cache != null && DateTime.UtcNow - cachedAt < TimeSpan.FromMinutes(2)) return cache;
            var list = new List<AppEntry>();
            var t = new Thread(() =>
            {
                object? shellObj = null, folderObj = null, itemsObj = null;
                try
                {
                    var type = Type.GetTypeFromProgID("Shell.Application");
                    if (type == null) return;
                    shellObj = Activator.CreateInstance(type);
                    if (shellObj == null) return;
                    dynamic shell = shellObj;
                    folderObj = shell.NameSpace("shell:AppsFolder");
                    if (folderObj == null) return;
                    dynamic folder = folderObj;
                    itemsObj = folder.Items();
                    if (itemsObj == null) return;
                    dynamic items = itemsObj;
                    int n = items.Count;
                    var seen = new HashSet<string>();
                    for (int i = 0; i < n; i++)
                    {
                        object? itObj = null;
                        try
                        {
                            itObj = items.Item(i);
                            if (itObj == null) continue;
                            dynamic it = itObj;
                            string name = it.Name;
                            string path = it.Path;
                            if (!string.IsNullOrWhiteSpace(name) && !string.IsNullOrWhiteSpace(path) && seen.Add(path))
                                list.Add(new AppEntry(path, name, ExtractIconBase64(path)));
                        }
                        catch { }
                        finally
                        {
                            if (itObj != null && Marshal.IsComObject(itObj))
                                try { Marshal.ReleaseComObject(itObj); } catch { }
                        }
                    }
                }
                catch { }
                finally
                {
                    if (itemsObj != null && Marshal.IsComObject(itemsObj)) try { Marshal.ReleaseComObject(itemsObj); } catch { }
                    if (folderObj != null && Marshal.IsComObject(folderObj)) try { Marshal.ReleaseComObject(folderObj); } catch { }
                    if (shellObj != null && Marshal.IsComObject(shellObj)) try { Marshal.ReleaseComObject(shellObj); } catch { }
                }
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
        if (string.IsNullOrWhiteSpace(cmd) || cmd.Length > 2048) return;
        Process.Start(new ProcessStartInfo("cmd.exe", "/c " + cmd) { UseShellExecute = false, CreateNoWindow = true });
    }

    public static (bool Ok, string? Err) OpenFileOrScript(string opt, string target)
    {
        string v = (target ?? "").Trim();
        if (v.Length == 0 || v.Length > 2048) return (false, "Path / command is empty");
        try
        {
            switch (opt)
            {
                case "folder":
                    if (!Directory.Exists(v)) return (false, $"Folder not found: {v}");
                    Process.Start(new ProcessStartInfo("explorer.exe", $"\"{v}\"") { UseShellExecute = false });
                    return (true, null);
                case "ps_hidden":
                    Process.Start(new ProcessStartInfo("powershell.exe",
                        $"-NoProfile -ExecutionPolicy Bypass -Command \"{v.Replace("\"", "\\\"")}\"")
                    { UseShellExecute = false, CreateNoWindow = true });
                    return (true, null);
                case "ps_visible":
                    Process.Start(new ProcessStartInfo("powershell.exe",
                        $"-NoExit -NoProfile -ExecutionPolicy Bypass -Command \"{v.Replace("\"", "\\\"")}\"")
                    { UseShellExecute = true });
                    return (true, null);
                default: // "open"
                    if (!File.Exists(v) && !Directory.Exists(v))
                        return (false, $"File / folder not found: {v}");
                    Process.Start(new ProcessStartInfo(v) { UseShellExecute = true });
                    return (true, null);
            }
        }
        catch (Exception ex)
        {
            return (false, "Failed to open file/script: " + ex.Message);
        }
    }
}

/// <summary>Akses Clipboard Windows aman (thread STA + retry) &amp; ekspansi variabel dinamis untuk Macro.</summary>
static class ClipboardHelper
{
    static readonly string[] DaysEn = { "Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday" };

    public static string GetText()
    {
        string result = "";
        var th = new Thread(() =>
        {
            for (int i = 0; i < 3; i++)
            {
                try
                {
                    if (Clipboard.ContainsText()) result = Clipboard.GetText();
                    return;
                }
                catch { Thread.Sleep(40); }
            }
        });
        th.SetApartmentState(ApartmentState.STA);
        th.IsBackground = true;
        th.Start();
        th.Join(1200);
        return result;
    }

    public static bool SetText(string text)
    {
        if (string.IsNullOrEmpty(text)) return false;
        bool ok = false;
        var th = new Thread(() =>
        {
            for (int i = 0; i < 3; i++)
            {
                try
                {
                    Clipboard.SetText(text);
                    ok = true;
                    return;
                }
                catch { Thread.Sleep(40); }
            }
        });
        th.SetApartmentState(ApartmentState.STA);
        th.IsBackground = true;
        th.Start();
        th.Join(1200);
        return ok;
    }

    /// <summary>Ganti variabel {date}, {time}, {datetime}, {day}, {clipboard}, {enter}, {tab}.</summary>
    public static string ExpandVariables(string raw)
    {
        if (string.IsNullOrEmpty(raw) || !raw.Contains('{')) return raw;
        var now = DateTime.Now;
        string s = raw;
        if (s.Contains("{date}", StringComparison.OrdinalIgnoreCase))
            s = s.Replace("{date}", now.ToString("yyyy-MM-dd"), StringComparison.OrdinalIgnoreCase);
        if (s.Contains("{time}", StringComparison.OrdinalIgnoreCase))
            s = s.Replace("{time}", now.ToString("HH:mm"), StringComparison.OrdinalIgnoreCase);
        if (s.Contains("{datetime}", StringComparison.OrdinalIgnoreCase))
            s = s.Replace("{datetime}", now.ToString("yyyy-MM-dd HH:mm"), StringComparison.OrdinalIgnoreCase);
        if (s.Contains("{day}", StringComparison.OrdinalIgnoreCase))
            s = s.Replace("{day}", DaysEn[(int)now.DayOfWeek], StringComparison.OrdinalIgnoreCase);
        if (s.Contains("{clipboard}", StringComparison.OrdinalIgnoreCase))
            s = s.Replace("{clipboard}", GetText(), StringComparison.OrdinalIgnoreCase);
        if (s.Contains("{enter}", StringComparison.OrdinalIgnoreCase))
            s = s.Replace("{enter}", "\n", StringComparison.OrdinalIgnoreCase);
        if (s.Contains("{tab}", StringComparison.OrdinalIgnoreCase))
            s = s.Replace("{tab}", "\t", StringComparison.OrdinalIgnoreCase);
        return s;
    }
}

record MacroState(bool Running, string Id, string Name, int Step, int TotalSteps, int Loop, int TotalLoops, string Label);

/// <summary>Menjalankan macro (18 jenis langkah + jeda adaptif + pengulangan kustom/∞) di sisi PC agar tetap jalan walau HP terputus.</summary>
sealed class MacroRunner
{
    static readonly HttpClient MacroHttp = new() { Timeout = TimeSpan.FromSeconds(8) };

    CancellationTokenSource? cts;
    long cancelGen;
    public event Action<string>? StateChanged;

    void NotifyState(string kind)
    {
        try { StateChanged?.Invoke(kind); } catch { }
    }

    public long CancelGen => Volatile.Read(ref cancelGen);

    public void Cancel()
    {
        Interlocked.Increment(ref cancelGen);
        var prev = Interlocked.Exchange(ref cts, null);
        if (prev != null)
        {
            try { prev.Cancel(); } catch { }
        }
        Input.ReleaseAllHeldKeys();
        Soundboard.StopAll();
    }

    static string StepDesc(JsonElement s)
    {
        var k = J.Str(s, "k") ?? "";
        var opt = J.Str(s, "opt") ?? "";
        return k switch
        {
            "launch" => "Opening " + (J.Str(s, "name") is { Length: > 0 } n ? n : "app"),
            "url" => "Opening URL",
            "cmd" => "Running command",
            "key" => "Pressing hotkey",
            "text" => "Typing text",
            "sys" => "System control",
            "sound" => "Playing " + (J.Str(s, "name") is { Length: > 0 } sn ? sn : "sound"),
            "delay" => $"Delay {Math.Clamp(J.Int(s, "ms"), 0, 60000)} ms",
            "mouse" => opt switch
            {
                "move" => "Moving cursor",
                "drag" => "Dragging cursor",
                "dclick" => "Double click",
                "rclick" => "Right click",
                "mclick" => "Middle click",
                "down" => "Holding left click",
                "up" => "Releasing left click",
                "scroll" => "Scrolling mouse",
                _ => "Left click",
            },
            "window" => opt switch
            {
                "focus" => "Focusing window",
                "maximize" => "Maximizing window",
                "minimize" => "Minimizing window",
                "snap_left" => "Snapping window left",
                "snap_right" => "Snapping window right",
                "kill" => "Force closing app",
                _ => "Closing window",
            },
            "wait" => opt switch
            {
                "win_close" => "Waiting for window close",
                "sound_done" => "Waiting for sound",
                _ => "Waiting for app",
            },
            "audio" => opt switch
            {
                "output" => "Switching audio output",
                "app_vol" => "Setting app volume",
                "app_mute" => "Muting app",
                "app_unmute" => "Unmuting app",
                "vol_up" => "Volume up",
                "vol_down" => "Volume down",
                _ => "Audio control",
            },
            "clipboard" => opt == "copy" ? "Copying to clipboard" : "Pasting text",
            "template" => "Dynamic text",
            "key_hold" => $"Holding key ({Math.Clamp(J.Int(s, "ms", 500), 50, 15000)} ms)",
            "file" => opt.StartsWith("ps") ? "Running PowerShell" : "Opening file / folder",
            "http" => $"HTTP {(string.IsNullOrWhiteSpace(opt) ? "GET" : opt.ToUpperInvariant())}",
            _ => "Running step",
        };
    }

    public void Run(string id, string name, JsonElement steps, int repeat, int stepDelayMs, Action<MacroState> onProgress, Action<string> onError)
    {
        if (steps.ValueKind != JsonValueKind.Array) return;
        var list = new List<JsonElement>();
        foreach (var e in steps.EnumerateArray())
        {
            if (list.Count >= 200) break;
            list.Add(e.Clone());   // wajib Clone: JsonDocument asal akan di-dispose
        }
        if (list.Count == 0) return;

        // repeat == 0 berarti Loop terus (∞) sampai Stop; 1..99 untuk jumlah ulang spesifik
        bool infinite = repeat == 0;
        int totalLoops = infinite ? 0 : Math.Clamp(repeat, 1, 99);
        int interDelay = Math.Clamp(stepDelayMs, 0, 20000);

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
                int r = 0;
                while (infinite || r < totalLoops)
                {
                    long loopStart = Environment.TickCount64;
                    for (int i = 0; i < list.Count; i++)
                    {
                        ct.ThrowIfCancellationRequested();
                        var s = list[i];
                        onProgress(new MacroState(true, id, name, i + 1, list.Count, r + 1, totalLoops, StepDesc(s)));
                        var k = J.Str(s, "k") ?? "";
                        var opt = J.Str(s, "opt") ?? "";
                        switch (k)
                        {
                            case "launch":
                                Launcher.Launch(J.Str(s, "v") ?? "");
                                break;
                            case "url":
                                Launcher.Url(J.Str(s, "v") ?? "");
                                break;
                            case "cmd":
                                Launcher.Cmd(ClipboardHelper.ExpandVariables(J.Str(s, "v") ?? ""));
                                break;
                            case "key":
                                Input.Combo(J.StrList(s, "mods"), J.Str(s, "key"));
                                break;
                            case "text":
                            {
                                string txt = ClipboardHelper.ExpandVariables(J.Str(s, "v") ?? "");
                                Input.Type(0, txt);
                                if (J.Str(s, "key") == "enter")
                                {
                                    await Task.Delay(60, ct);
                                    Input.Combo(null, "Enter");
                                }
                                break;
                            }
                            case "sys":
                                await ExecSysStepAsync(J.Str(s, "v") ?? "", J.Int(s, "ms", 50));
                                break;
                            case "sound":
                            {
                                var (ok, err) = Soundboard.Play(J.Str(s, "v") ?? "", J.Int(s, "ms", 100), J.Str(s, "name"), out var doneTask);
                                if (!ok && err != null) onError(err);
                                else if (opt == "wait" || J.Str(s, "key") == "wait")
                                {
                                    await Task.WhenAny(doneTask, Task.Delay(300_000, ct));
                                    ct.ThrowIfCancellationRequested();
                                }
                                break;
                            }
                            case "delay":
                                await Task.Delay(Math.Clamp(J.Int(s, "ms"), 0, 60000), ct);
                                break;
                            case "mouse":
                                await ExecMouseStepAsync(opt, J.Int(s, "x", 500), J.Int(s, "y", 500), J.Int(s, "x2", 700), J.Int(s, "y2", 500), J.Int(s, "ms", 0), ct);
                                break;
                            case "window":
                            {
                                var (ok, err) = WindowControl.ManageWindow(opt, J.Str(s, "v"));
                                if (!ok && err != null) onError(err);
                                break;
                            }
                            case "wait":
                                await ExecWaitStepAsync(opt, J.Str(s, "v") ?? "", J.Int(s, "ms", 15000), ct);
                                break;
                            case "audio":
                            {
                                var (ok, err) = ExecAudioStep(opt, J.Str(s, "v") ?? "", J.Int(s, "ms", 50));
                                if (!ok && err != null) onError(err);
                                break;
                            }
                            case "clipboard":
                                await ExecClipboardStepAsync(opt, J.Str(s, "v") ?? "", ct);
                                break;
                            case "template":
                                await ExecTemplateStepAsync(opt, J.Str(s, "v") ?? "", J.Str(s, "key") == "enter", ct);
                                break;
                            case "key_hold":
                                await ExecKeyHoldStepAsync(J.StrList(s, "mods"), J.Str(s, "key"), J.Int(s, "ms", 500), ct);
                                break;
                            case "file":
                            {
                                var (ok, err) = Launcher.OpenFileOrScript(opt, ClipboardHelper.ExpandVariables(J.Str(s, "v") ?? ""));
                                if (!ok && err != null) onError(err);
                                break;
                            }
                            case "http":
                            {
                                var (ok, err) = await ExecHttpStepAsync(opt, J.Str(s, "v") ?? "", J.Str(s, "key") ?? "", J.Str(s, "name") ?? "", ct);
                                if (!ok && err != null) onError(err);
                                break;
                            }
                        }
                        if (k != "delay" && k != "wait" && interDelay > 0)
                            await Task.Delay(interDelay, ct);
                    }
                    r++;
                    // Proteksi CPU untuk loop tak terbatas dengan jeda 0 ms
                    if (infinite && Environment.TickCount64 - loopStart < 50)
                        await Task.Delay(50, ct);
                }
            }
            catch (OperationCanceledException) { }
            catch (Exception ex) { onError("Macro failed: " + ex.Message); }
            finally
            {
                Input.ReleaseAllHeldKeys();
                if (Interlocked.CompareExchange(ref cts, null, local) == local)
                    onProgress(new MacroState(false, "", "", 0, 0, 0, 0, ""));
                try { local.Dispose(); } catch { }
            }
        });
    }

    static async Task ExecMouseStepAsync(string opt, int xPermille, int yPermille, int x2Permille, int y2Permille, int ms, CancellationToken ct)
    {
        if (opt == "drag")
        {
            double sx = Math.Clamp(xPermille, 0, 1000) / 1000.0;
            double sy = Math.Clamp(yPermille, 0, 1000) / 1000.0;
            double ex = Math.Clamp(x2Permille, 0, 1000) / 1000.0;
            double ey = Math.Clamp(y2Permille, 0, 1000) / 1000.0;
            int durMs = Math.Clamp(ms <= 0 ? 400 : ms, 50, 10000);

            Input.MoveAbs(sx, sy, "move");
            await Task.Delay(25, ct);
            Input.Button("left", "down");
            try
            {
                await Task.Delay(30, ct);
                int steps = Math.Clamp(durMs / 10, 6, 400);
                var sw = Stopwatch.StartNew();
                for (int k = 1; k <= steps; k++)
                {
                    ct.ThrowIfCancellationRequested();
                    double t = (double)k / steps;
                    double smooth = t * t * (3.0 - 2.0 * t);
                    double u = 0.35 * smooth + 0.65 * t;
                    Input.MoveAbs(sx + (ex - sx) * u, sy + (ey - sy) * u, "move");
                    long targetMs = (long)Math.Round(durMs * t);
                    int wait = (int)(targetMs - sw.ElapsedMilliseconds);
                    if (wait > 0) await Task.Delay(wait, ct);
                }
                Input.MoveAbs(ex, ey, "move");
                await Task.Delay(30, ct);
            }
            finally
            {
                Input.Button("left", "up");
            }
            return;
        }
        if (opt == "scroll")
        {
            if (xPermille >= 0 && yPermille >= 0)
                Input.MoveAbs(xPermille / 1000.0, yPermille / 1000.0, "move");
            int notches = Math.Clamp(ms, -25, 25);
            if (notches != 0) Input.Scroll(0, notches * 120);
            return;
        }
        string act = string.IsNullOrWhiteSpace(opt) ? "click" : opt;
        if (xPermille < 0 || yPermille < 0)
        {
            switch (act)
            {
                case "click": Input.Button("left", "click"); break;
                case "dclick":
                    Input.Button("left", "click");
                    await Task.Delay(40, ct);
                    Input.Button("left", "click");
                    break;
                case "rclick": Input.Button("right", "click"); break;
                case "mclick": Input.Button("middle", "click"); break;
                case "down": Input.Button("left", "down"); break;
                case "up": Input.Button("left", "up"); break;
            }
            return;
        }
        Input.MoveAbs(Math.Clamp(xPermille, 0, 1000) / 1000.0, Math.Clamp(yPermille, 0, 1000) / 1000.0, act);
    }

    static async Task ExecWaitStepAsync(string opt, string target, int timeoutMs, CancellationToken ct)
    {
        int limit = Math.Clamp(timeoutMs, 500, 120_000);
        if (opt == "sound_done")
        {
            await Soundboard.WaitCurrentAsync(limit, ct);
            return;
        }
        if (string.IsNullOrWhiteSpace(target)) return;
        bool waitClose = opt == "win_close";
        long deadline = Environment.TickCount64 + limit;
        while (!ct.IsCancellationRequested && Environment.TickCount64 < deadline)
        {
            bool open = WindowControl.IsWindowOpen(target);
            if ((!waitClose && open) || (waitClose && !open)) return;
            await Task.Delay(250, ct);
        }
    }

    (bool Ok, string? Err) ExecAudioStep(string opt, string target, int val)
    {
        switch (opt)
        {
            case "output":
            {
                var r = AudioController.SetDefaultOutput(target);
                if (r.Ok) NotifyState("output");
                return r;
            }
            case "app_vol":
                if (string.IsNullOrWhiteSpace(target)) return (false, "Audio app name is empty");
                AudioController.SetApp(0, target, null, Math.Clamp(val, 0, 100), null);
                NotifyState("mixer");
                return (true, null);
            case "app_mute":
                if (string.IsNullOrWhiteSpace(target)) return (false, "Audio app name is empty");
                AudioController.SetApp(0, target, null, null, true);
                NotifyState("mixer");
                return (true, null);
            case "app_unmute":
                if (string.IsNullOrWhiteSpace(target)) return (false, "Audio app name is empty");
                AudioController.SetApp(0, target, null, null, false);
                NotifyState("mixer");
                return (true, null);
            case "vol_up":
                AudioController.Step(Math.Clamp(val <= 0 ? 10 : val, 1, 50));
                NotifyState("audio");
                return (true, null);
            case "vol_down":
                AudioController.Step(-Math.Clamp(val <= 0 ? 10 : val, 1, 50));
                NotifyState("audio");
                return (true, null);
            default:
                return (true, null);
        }
    }

    static async Task ExecClipboardStepAsync(string opt, string rawText, CancellationToken ct)
    {
        string text = ClipboardHelper.ExpandVariables(rawText);
        if (string.IsNullOrEmpty(text)) return;
        string? prev = opt == "paste_keep" ? ClipboardHelper.GetText() : null;
        if (!ClipboardHelper.SetText(text)) return;
        if (opt == "paste" || opt == "paste_keep")
        {
            await Task.Delay(45, ct);
            Input.Combo(new[] { "ctrl" }, "V");
            if (opt == "paste_keep" && prev != null)
            {
                await Task.Delay(160, ct);
                if (prev.Length > 0) ClipboardHelper.SetText(prev);
            }
        }
    }

    static async Task ExecTemplateStepAsync(string opt, string rawText, bool pressEnter, CancellationToken ct)
    {
        string text = ClipboardHelper.ExpandVariables(rawText);
        if (string.IsNullOrEmpty(text)) return;
        if (opt == "paste")
        {
            await ExecClipboardStepAsync("paste_keep", text, ct);
        }
        else
        {
            Input.Type(0, text);
        }
        if (pressEnter)
        {
            await Task.Delay(60, ct);
            Input.Combo(null, "Enter");
        }
    }

    static async Task ExecKeyHoldStepAsync(List<string> mods, string? key, int holdMs, CancellationToken ct)
    {
        int ms = Math.Clamp(holdMs, 50, 15000);
        var held = Input.KeyDown(mods, key);
        if (held.Count == 0) return;
        try
        {
            await Task.Delay(ms, ct);
        }
        finally
        {
            Input.KeyUp(held);
        }
    }

    static async Task<(bool Ok, string? Err)> ExecHttpStepAsync(string opt, string url, string body, string headerLine, CancellationToken ct)
    {
        if (!Uri.TryCreate(url.Trim(), UriKind.Absolute, out var uri) ||
            (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps))
        {
            return (false, "HTTP URL must start with http:// or https://");
        }
        try
        {
            var method = opt.ToUpperInvariant() switch
            {
                "POST" => HttpMethod.Post,
                "PUT" => HttpMethod.Put,
                _ => HttpMethod.Get,
            };
            using var req = new HttpRequestMessage(method, uri);
            if (!string.IsNullOrWhiteSpace(headerLine))
            {
                int colon = headerLine.IndexOf(':');
                if (colon > 0)
                {
                    string hName = headerLine[..colon].Trim();
                    string hVal = headerLine[(colon + 1)..].Trim();
                    if (hName.Length > 0 && !hName.Equals("Content-Type", StringComparison.OrdinalIgnoreCase))
                        req.Headers.TryAddWithoutValidation(hName, hVal);
                }
            }
            if ((method == HttpMethod.Post || method == HttpMethod.Put) && !string.IsNullOrEmpty(body))
            {
                string expanded = ClipboardHelper.ExpandVariables(body);
                string trimmed = expanded.TrimStart();
                string mediaType = (trimmed.StartsWith('{') || trimmed.StartsWith('[')) ? "application/json" : "text/plain";
                req.Content = new StringContent(expanded, Encoding.UTF8, mediaType);
            }
            using var resp = await MacroHttp.SendAsync(req, ct);
            if (!resp.IsSuccessStatusCode)
                return (false, $"HTTP {(int)resp.StatusCode} {resp.ReasonPhrase}");
            return (true, null);
        }
        catch (OperationCanceledException) { throw; }
        catch (Exception ex)
        {
            return (false, "HTTP failed: " + ex.Message);
        }
    }

    async Task ExecSysStepAsync(string act, int val)
    {
        switch (act)
        {
            case "playpause": Input.Combo(null, "MediaPlayPause"); break;
            case "next": Input.Combo(null, "MediaNext"); break;
            case "prev": Input.Combo(null, "MediaPrev"); break;
            case "media_stop": Input.Combo(null, "MediaStop"); break;
            case "mute": AudioController.ToggleMute(); NotifyState("audio"); break;
            case "mic_toggle": AudioController.ToggleMic(); NotifyState("audio"); break;
            case "vol_set": AudioController.SetVolume(val); NotifyState("audio"); break;
            case "bright_set": SystemControl.QueueBrightness(val); break;
            case "win_switch": WindowControl.Switch(false); break;
            case "close_win": Input.Combo(new[] { "alt" }, "F4"); break;
            case "desktop": Input.Combo(new[] { "win" }, "D"); break;
            case "screenshot": Input.Combo(new[] { "win" }, "PrintScreen"); break;
            case "snip": Input.Combo(new[] { "win", "shift" }, "S"); break;
            case "wifi_toggle": await SystemControl.ToggleWifiAsync(); NotifyState("sys"); break;
            case "bt_toggle": await SystemControl.ToggleBluetoothAsync(); NotifyState("sys"); break;
            case "power_saver": SystemControl.SetPowerPlan("saver"); break;
            case "power_balanced": SystemControl.SetPowerPlan("balanced"); break;
            case "power_high": SystemControl.SetPowerPlan("high"); break;
            case "lock": Power.Do("lock"); break;
            case "sleep": Power.Do("sleep"); break;
            case "restart": Power.Do("restart"); break;
            case "shutdown": Power.Do("shutdown"); break;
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
    static IntPtr lastHwnd;
    static uint lastPid;
    static string lastProc = "";

    static readonly HashSet<string> ProtectedProcs = new(StringComparer.OrdinalIgnoreCase)
    {
        "system", "idle", "smss", "csrss", "wininit", "winlogon", "services", "lsass",
        "svchost", "dwm", "explorer", "taskmgr", "pcremote", "audiodg", "fontdrvhost",
        "sihost", "ctfmon", "runtimebroker", "searchhost", "shellexperiencehost",
    };

    static readonly System.Collections.Concurrent.ConcurrentDictionary<string, string> LiveIconCache =
        new(StringComparer.OrdinalIgnoreCase);

    public static void TrimLiveIconCache() => LiveIconCache.Clear();

    static string ResolveRealProcess(IntPtr hwnd, uint pid) => ResolveRealProcess(hwnd, pid, out _);

    static string ResolveRealProcess(IntPtr hwnd, uint pid, out uint realPid)
    {
        realPid = pid;
        string proc = "";
        try
        {
            using var p = Process.GetProcessById((int)pid);
            proc = (p.ProcessName ?? "").ToLowerInvariant();
        }
        catch { return ""; }

        // Aplikasi Microsoft Store / UWP (WhatsApp Store, Photos, Apple Music, Media Player, Netflix) berjalan di dalam ApplicationFrameHost.
        // Cari child window untuk mendapatkan PID & nama proses aplikasi UWP yang asli!
        if (proc == "applicationframehost")
        {
            uint realChildPid = 0;
            EnumChildWindows(hwnd, (child, _) =>
            {
                GetWindowThreadProcessId(child, out uint cpid);
                if (cpid != 0 && cpid != pid)
                {
                    realChildPid = cpid;
                    return false;
                }
                return true;
            }, IntPtr.Zero);
            if (realChildPid != 0)
            {
                try
                {
                    using var cp = Process.GetProcessById((int)realChildPid);
                    string childProc = (cp.ProcessName ?? "").ToLowerInvariant();
                    if (childProc.Length > 0)
                    {
                        realPid = realChildPid;
                        return childProc;
                    }
                }
                catch { }
            }
        }
        return proc;
    }

    static string TryGetProcessExePath(uint pid)
    {
        if (pid == 0) return "";
        IntPtr hProc = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid);
        if (hProc == IntPtr.Zero) return "";
        try
        {
            var sb = new StringBuilder(512);
            uint size = (uint)sb.Capacity;
            if (QueryFullProcessImageNameW(hProc, 0, sb, ref size) && size > 0)
                return sb.ToString();
        }
        catch { }
        finally { CloseHandle(hProc); }
        return "";
    }

    static string HIconToPngBase64(IntPtr hIcon)
    {
        if (hIcon == IntPtr.Zero) return "";
        try
        {
            using var ico = Icon.FromHandle(hIcon);
            using var bmp = ico.ToBitmap();
            if (bmp.Width <= 0 || bmp.Height <= 0) return "";
            using var ms = new MemoryStream();
            bmp.Save(ms, ImageFormat.Png);
            return Convert.ToBase64String(ms.ToArray());
        }
        catch { return ""; }
    }

    static string ExtractLiveIconBase64(IntPtr hwnd, string exePath, string cacheKey)
    {
        if (LiveIconCache.TryGetValue(cacheKey, out var cached)) return cached;

        string b64 = "";
        // Tier 1: Shell image factory pada file .exe (ikon HD 44x44 Win11 paling tajam)
        if (exePath.Length > 0 && File.Exists(exePath))
            b64 = Launcher.ExtractPathIconBase64(exePath);

        // Tier 2: WM_GETICON / GCLP_HICON dengan timeout 70 ms (aman dari aplikasi hang & mendukung UWP/Electron)
        if (b64.Length == 0 && hwnd != IntPtr.Zero)
        {
            IntPtr hIcon = IntPtr.Zero;
            if (SendMessageTimeoutW(hwnd, WM_GETICON, (IntPtr)ICON_BIG, IntPtr.Zero, SMTO_ABORTIFHUNG | SMTO_BLOCK, 70, out var r1) != IntPtr.Zero && r1 != IntPtr.Zero)
                hIcon = r1;
            else if (SendMessageTimeoutW(hwnd, WM_GETICON, (IntPtr)ICON_SMALL2, IntPtr.Zero, SMTO_ABORTIFHUNG | SMTO_BLOCK, 70, out var r2) != IntPtr.Zero && r2 != IntPtr.Zero)
                hIcon = r2;
            else if (SendMessageTimeoutW(hwnd, WM_GETICON, (IntPtr)ICON_SMALL, IntPtr.Zero, SMTO_ABORTIFHUNG | SMTO_BLOCK, 70, out var r3) != IntPtr.Zero && r3 != IntPtr.Zero)
                hIcon = r3;
            else
            {
                hIcon = GetClassLongPtrW(hwnd, GCLP_HICON);
                if (hIcon == IntPtr.Zero) hIcon = GetClassLongPtrW(hwnd, GCLP_HICONSM);
            }
            if (hIcon != IntPtr.Zero) b64 = HIconToPngBase64(hIcon);
        }

        // Tier 3: ExtractAssociatedIcon fallback
        if (b64.Length == 0 && exePath.Length > 0 && File.Exists(exePath))
        {
            try
            {
                using var ico = Icon.ExtractAssociatedIcon(exePath);
                if (ico != null)
                {
                    using var bmp = ico.ToBitmap();
                    using var ms = new MemoryStream();
                    bmp.Save(ms, ImageFormat.Png);
                    b64 = Convert.ToBase64String(ms.ToArray());
                }
            }
            catch { }
        }

        if (LiveIconCache.Count >= 160) LiveIconCache.Clear();
        LiveIconCache[cacheKey] = b64;
        return b64;
    }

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

    public static void BringToFront(IntPtr target)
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

            var sb = new StringBuilder(256);
            int len = GetWindowTextW(hwnd, sb, sb.Capacity);
            string title = len > 0 ? sb.ToString() : "";

            GetWindowThreadProcessId(hwnd, out uint pid);
            if (pid == 0) return new ActiveApp("", title);

            string proc;
            lock (Gate)
            {
                // Kunci cache berdasarkan pasangan (hwnd, pid) agar 2 aplikasi UWP berbeda dalam ApplicationFrameHost tidak saling tertukar!
                if (hwnd == lastHwnd && pid == lastPid && lastProc.Length > 0 && lastProc != "applicationframehost")
                {
                    proc = lastProc;
                }
                else
                {
                    proc = ResolveRealProcess(hwnd, pid);
                    lastHwnd = hwnd;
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

    public static List<ActiveApp> ListOpenWindows()
    {
        var res = new List<ActiveApp>();
        var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        try
        {
            foreach (var h in ListWindows())
            {
                var sb = new StringBuilder(256);
                int len = GetWindowTextW(h, sb, sb.Capacity);
                string title = len > 0 ? sb.ToString().Trim() : "";
                GetWindowThreadProcessId(h, out uint pid);
                if (pid == 0) continue;
                string proc = ResolveRealProcess(h, pid);
                if (proc.Length == 0 || proc is "pcremote" or "alldeck") continue;
                if (seen.Add(proc)) res.Add(new ActiveApp(proc, title));
            }
        }
        catch { }
        return res.OrderBy(x => x.Proc, StringComparer.OrdinalIgnoreCase).ToList();
    }

    public sealed record PeekWindowInfo(long Hwnd, string Proc, string Title, int Width, int Height, bool Minimized, bool Active);
    public sealed record LiveWindowInfo(long Hwnd, string Proc, string Title, string IconKey, string Icon, bool Minimized, bool Active);

    /// <summary>Mendaftar semua jendela aplikasi aktif secara real-time (urut Z-order Alt+Tab + ikon asli ter-cache) untuk Launcher kategori Live.</summary>
    public static List<LiveWindowInfo> ListLiveWindows()
    {
        var res = new List<LiveWindowInfo>();
        int myPid = Environment.ProcessId;
        IntPtr fg = ActiveRoot();
        try
        {
            foreach (var h in ListWindows())
            {
                GetWindowThreadProcessId(h, out uint pid);
                if (pid == 0 || pid == (uint)myPid) continue;
                string proc = ResolveRealProcess(h, pid, out uint realPid);
                if (proc.Length == 0 || proc is "pcremote" or "alldeck" or "progman" or "workerw") continue;

                var sb = new StringBuilder(256);
                int len = GetWindowTextW(h, sb, sb.Capacity);
                string title = len > 0 ? sb.ToString().Trim() : "";
                if (title.Length == 0) continue;
                if (proc == "explorer" && title.Equals("Program Manager", StringComparison.OrdinalIgnoreCase)) continue;

                string exePath = TryGetProcessExePath(realPid);
                string iconKey = exePath.Length > 0
                    ? exePath.ToLowerInvariant()
                    : (proc == "applicationframehost" ? $"{proc}:{title.ToLowerInvariant()}" : proc);
                string icon = ExtractLiveIconBase64(h, exePath, iconKey);
                res.Add(new LiveWindowInfo(h.ToInt64(), proc, title, iconKey, icon, IsIconic(h), h == fg));
                if (res.Count >= 48) break;
            }
        }
        catch { }
        return res;
    }

    /// <summary>
    /// Mengambil persegi panjang jendela utuh (GetWindowRect) dan batas tampak tanpa bayangan Win11 (DWMWA_EXTENDED_FRAME_BOUNDS).
    /// Mengembalikan false bila jendela sudah tertutup atau tidak valid.
    /// </summary>
    public static bool TryGetWindowCaptureRects(IntPtr hwnd, out Rectangle winRect, out Rectangle visRect, out bool minimized)
    {
        winRect = Rectangle.Empty;
        visRect = Rectangle.Empty;
        minimized = false;
        if (hwnd == IntPtr.Zero || !IsWindow(hwnd)) return false;
        minimized = IsIconic(hwnd);
        if (minimized) return true;

        if (!GetWindowRect(hwnd, out var wr)) return false;
        int rawW = wr.Right - wr.Left;
        int rawH = wr.Bottom - wr.Top;
        if (rawW < 16 || rawH < 16) return false;
        winRect = new Rectangle(wr.Left, wr.Top, rawW, rawH);

        if (DwmGetWindowAttribute(hwnd, DWMWA_EXTENDED_FRAME_BOUNDS, out RECT er, Marshal.SizeOf<RECT>()) == 0 &&
            er.Right > er.Left && er.Bottom > er.Top)
        {
            int l = Math.Clamp(er.Left, wr.Left, wr.Right - 1);
            int t = Math.Clamp(er.Top, wr.Top, wr.Bottom - 1);
            int r = Math.Clamp(er.Right, l + 1, wr.Right);
            int b = Math.Clamp(er.Bottom, t + 1, wr.Bottom);
            if (r - l >= 16 && b - t >= 16)
            {
                visRect = new Rectangle(l, t, r - l, b - t);
                return true;
            }
        }

        visRect = winRect;
        return true;
    }

    /// <summary>Mendaftar semua jendela top-level yang dapat di-Peek (termasuk beberapa jendela dari aplikasi yang sama, urut Z-order).</summary>
    public static List<PeekWindowInfo> ListPeekWindows()
    {
        var res = new List<PeekWindowInfo>();
        int myPid = Environment.ProcessId;
        IntPtr fg = ActiveRoot();
        try
        {
            foreach (var h in ListWindows())
            {
                GetWindowThreadProcessId(h, out uint pid);
                if (pid == 0 || pid == (uint)myPid) continue;
                string proc = ResolveRealProcess(h, pid);
                if (proc.Length == 0 || proc is "pcremote" or "alldeck" or "progman" or "workerw") continue;

                var sb = new StringBuilder(256);
                int len = GetWindowTextW(h, sb, sb.Capacity);
                string title = len > 0 ? sb.ToString().Trim() : "";
                if (title.Length == 0) continue;
                if (proc == "explorer" && title.Equals("Program Manager", StringComparison.OrdinalIgnoreCase)) continue;

                bool min = IsIconic(h);
                int w = 0, ht = 0;
                if (!min && TryGetWindowCaptureRects(h, out _, out var vr, out _))
                {
                    w = vr.Width;
                    ht = vr.Height;
                    if (w < 64 || ht < 64) continue;
                }
                res.Add(new PeekWindowInfo(h.ToInt64(), proc, title, w, ht, min, h == fg));
            }
        }
        catch { }
        return res;
    }

    public static bool TryGetWindowInfo(IntPtr hwnd, out string proc, out string title)
    {
        proc = "";
        title = "";
        if (hwnd == IntPtr.Zero || !IsWindow(hwnd)) return false;
        GetWindowThreadProcessId(hwnd, out uint pid);
        if (pid != 0) proc = ResolveRealProcess(hwnd, pid);
        var sb = new StringBuilder(256);
        int len = GetWindowTextW(hwnd, sb, sb.Capacity);
        if (len > 0) title = sb.ToString().Trim();
        if (title.Length == 0) title = proc.Length > 0 ? proc : "Window";
        return true;
    }

    public static bool RestoreWindow(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero || !IsWindow(hwnd)) return false;
        if (IsIconic(hwnd)) ShowWindow(hwnd, SW_RESTORE);
        BringToFront(hwnd);
        return true;
    }

    public static bool MinimizeWindow(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero || !IsWindow(hwnd)) return false;
        return ShowWindow(hwnd, SW_MINIMIZE);
    }

    public static bool CloseWindow(IntPtr hwnd)
    {
        if (hwnd == IntPtr.Zero || !IsWindow(hwnd)) return false;
        return PostMessageW(hwnd, WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
    }

    static IntPtr FindWindowByTarget(string target)
    {
        string q = target.Trim().ToLowerInvariant();
        if (q.EndsWith(".exe")) q = q[..^4];
        if (q.Length == 0) return IntPtr.Zero;

        IntPtr titleMatch = IntPtr.Zero;
        foreach (var h in ListWindows())
        {
            GetWindowThreadProcessId(h, out uint pid);
            if (pid != 0)
            {
                string proc = ResolveRealProcess(h, pid);
                if (proc == q || (q.Length >= 3 && proc.Contains(q, StringComparison.OrdinalIgnoreCase)))
                    return h;
            }
            if (titleMatch == IntPtr.Zero)
            {
                var sb = new StringBuilder(256);
                int len = GetWindowTextW(h, sb, sb.Capacity);
                if (len > 0 && sb.ToString().Contains(q, StringComparison.OrdinalIgnoreCase))
                    titleMatch = h;
            }
        }
        return titleMatch;
    }

    public static bool IsWindowOpen(string target)
    {
        string q = target.Trim().ToLowerInvariant();
        if (q.EndsWith(".exe")) q = q[..^4];
        if (q.Length == 0) return false;
        if (FindWindowByTarget(q) != IntPtr.Zero) return true;
        try
        {
            foreach (var p in Process.GetProcesses())
            {
                try
                {
                    if (string.Equals(p.ProcessName, q, StringComparison.OrdinalIgnoreCase))
                        return true;
                }
                catch { }
                finally { p.Dispose(); }
            }
        }
        catch { }
        return false;
    }

    public static (bool Ok, string? Err) ManageWindow(string action, string? target)
    {
        string act = (action ?? "focus").Trim().ToLowerInvariant();
        string q = (target ?? "").Trim();
        if (q.EndsWith(".exe", StringComparison.OrdinalIgnoreCase)) q = q[..^4];

        if (act == "kill")
        {
            if (q.Length == 0) return (false, "App name to close is empty");
            if (ProtectedProcs.Contains(q)) return (false, $"System process \"{q}\" is protected and cannot be force-closed");
            int killed = 0;
            try
            {
                foreach (var p in Process.GetProcesses())
                {
                    try
                    {
                        if (string.Equals(p.ProcessName, q, StringComparison.OrdinalIgnoreCase) && !ProtectedProcs.Contains(p.ProcessName))
                        {
                            p.Kill(entireProcessTree: false);
                            killed++;
                        }
                    }
                    catch { }
                    finally { p.Dispose(); }
                }
            }
            catch { }
            return killed > 0 ? (true, null) : (false, $"App \"{q}\" is not currently running");
        }

        IntPtr hwnd = q.Length > 0 ? FindWindowByTarget(q) : ActiveRoot();
        if (hwnd == IntPtr.Zero)
            return q.Length > 0 ? (false, $"Window \"{q}\" not found") : (false, "No active window");

        switch (act)
        {
            case "focus":
                BringToFront(hwnd);
                return (true, null);
            case "maximize":
                BringToFront(hwnd);
                ShowWindow(hwnd, SW_MAXIMIZE);
                return (true, null);
            case "minimize":
                ShowWindow(hwnd, SW_MINIMIZE);
                return (true, null);
            case "snap_left":
                BringToFront(hwnd);
                Thread.Sleep(60);
                Input.Combo(new[] { "win" }, "Left");
                return (true, null);
            case "snap_right":
                BringToFront(hwnd);
                Thread.Sleep(60);
                Input.Combo(new[] { "win" }, "Right");
                return (true, null);
            case "close":
                PostMessageW(hwnd, WM_CLOSE, IntPtr.Zero, IntPtr.Zero);
                return (true, null);
            default:
                BringToFront(hwnd);
                return (true, null);
        }
    }
}

record SysSnap(string Wifi, string Bt, int Brightness, string TimerAction, int TimerSec);

/// <summary>Kontrol Wi-Fi, Bluetooth (WinRT Radio API) &amp; kecerahan layar (\\.\LCD IOCTL native + DDC/CI + SWbemLocator fallback + Gamma).</summary>
static class SystemControl
{
    static readonly object BrightGate = new();
    static int pendingBrightness = -1;
    static bool brightRunning;
    static int lcdState;        // 0 = belum dicek, 1 = tersedia, -1 = tidak tersedia
    static long lcdCheckedAt;
    static int wmiState;        // 0 = belum dicek, 1 = tersedia, -1 = tidak tersedia
    static long wmiCheckedAt;
    static volatile int softBrightness = 100;
    static int radioAccessState; // 0 = belum dicek, 1 = Allowed, -1 = Denied
    static string cachedWifi = "none";
    static string cachedBt = "none";
    static long lastRadioCheckTick;
    public static event Action? BrightnessApplied;

    public static void InvalidateRadioCache() => Volatile.Write(ref lastRadioCheckTick, 0);

    public static void SetPowerPlan(string plan)
    {
        string guid = plan switch
        {
            "saver" => "a1841308-3541-4fab-bc81-f71556f20b4a",
            "high" => "8c5e7fda-e8bf-4a96-9a85-a6e23a8c635c",
            _ => "381b4222-f694-41f0-9685-ff5bb260df2e", // Balanced
        };
        try
        {
            Process.Start(new ProcessStartInfo("powercfg.exe", "/setactive " + guid)
            { UseShellExecute = false, CreateNoWindow = true });
        }
        catch { }
    }

    public static async Task<SysSnap> SnapshotAsync(bool forceRadio = false)
    {
        long now = Environment.TickCount64;
        string wifi = cachedWifi, bt = cachedBt;
        if (forceRadio || now - Volatile.Read(ref lastRadioCheckTick) >= 10_000)
        {
            try
            {
                int access = Volatile.Read(ref radioAccessState);
                if (access == 0)
                {
                    var st = await Radio.RequestAccessAsync();
                    access = st == RadioAccessStatus.Allowed ? 1 : -1;
                    Volatile.Write(ref radioAccessState, access);
                }
                if (access == 1)
                {
                    var radios = await Radio.GetRadiosAsync();
                    bool hasW = false, wOn = false, hasB = false, bOn = false;
                    foreach (var r in radios)
                    {
                        if (r.Kind == RadioKind.WiFi) { hasW = true; if (r.State == RadioState.On) wOn = true; }
                        else if (r.Kind == RadioKind.Bluetooth) { hasB = true; if (r.State == RadioState.On) bOn = true; }
                    }
                    wifi = hasW ? (wOn ? "on" : "off") : "none";
                    bt = hasB ? (bOn ? "on" : "off") : "none";
                    cachedWifi = wifi;
                    cachedBt = bt;
                    Volatile.Write(ref lastRadioCheckTick, now);
                }
            }
            catch { }
        }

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
            Volatile.Write(ref radioAccessState, access == RadioAccessStatus.Allowed ? 1 : -1);
            if (access != RadioAccessStatus.Allowed)
                return (false, $"Windows denied permission to toggle {label}");

            var radios = await Radio.GetRadiosAsync();
            var list = new List<Radio>();
            foreach (var r in radios)
                if (r.Kind == kind) list.Add(r);

            if (list.Count == 0)
                return (false, $"{label} is not available on this PC");

            bool anyOn = list.Any(r => r.State == RadioState.On);
            var target = anyOn ? RadioState.Off : RadioState.On;
            bool ok = false;
            foreach (var r in list)
            {
                var st = await r.SetStateAsync(target);
                if (st == RadioAccessStatus.Allowed) ok = true;
            }
            if (!ok) return (false, $"Failed to toggle {label}");
            InvalidateRadioCache();
            await Task.Delay(250);
            return (true, null);
        }
        catch (Exception ex)
        {
            return (false, $"Failed to toggle {label}: {ex.Message}");
        }
    }

    // ---- Kecerahan layar (\\.\LCD IOCTL native -> DDC/CI -> SWbemLocator fallback -> Gamma) ----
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
                    if (target < 0) { brightRunning = false; break; }
                }
                ApplyBrightness(target);
            }
            try { BrightnessApplied?.Invoke(); } catch { }
        });
    }

    static bool LcdAllowed() =>
        Volatile.Read(ref lcdState) != -1 || Environment.TickCount64 - Volatile.Read(ref lcdCheckedAt) > 60_000;

    static void SetLcdState(bool ok)
    {
        Volatile.Write(ref lcdState, ok ? 1 : -1);
        Volatile.Write(ref lcdCheckedAt, Environment.TickCount64);
    }

    static bool WmiAllowed() =>
        Volatile.Read(ref wmiState) != -1 || Environment.TickCount64 - Volatile.Read(ref wmiCheckedAt) > 60_000;

    static void SetWmiState(bool ok)
    {
        Volatile.Write(ref wmiState, ok ? 1 : -1);
        Volatile.Write(ref wmiCheckedAt, Environment.TickCount64);
    }

    static bool TryGetLcdBrightness(out int value)
    {
        value = -1;
        IntPtr h = CreateFileW(@"\\.\LCD", GENERIC_READ, FILE_SHARE_READ_WRITE, IntPtr.Zero, OPEN_EXISTING, 0, IntPtr.Zero);
        if (h == IntPtr.Zero || h == new IntPtr(-1))
        {
            SetLcdState(false);
            return false;
        }
        try
        {
            if (DeviceIoControl(h, IOCTL_VIDEO_QUERY_DISPLAY_BRIGHTNESS, IntPtr.Zero, 0,
                    out var db, (uint)Marshal.SizeOf<DISPLAY_BRIGHTNESS>(), out _, IntPtr.Zero))
            {
                bool onBattery = GetSystemPowerStatus(out var ps) && ps.ACLineStatus == 0;
                byte raw = onBattery ? db.ucDCBrightness : db.ucACBrightness;
                value = Math.Clamp((int)raw, 0, 100);
                softBrightness = value;
                SetLcdState(true);
                return true;
            }
            SetLcdState(false);
            return false;
        }
        catch
        {
            SetLcdState(false);
            return false;
        }
        finally
        {
            CloseHandle(h);
        }
    }

    static bool TrySetLcdBrightness(int pct)
    {
        IntPtr h = CreateFileW(@"\\.\LCD", GENERIC_READ | GENERIC_WRITE, FILE_SHARE_READ_WRITE, IntPtr.Zero, OPEN_EXISTING, 0, IntPtr.Zero);
        if (h == IntPtr.Zero || h == new IntPtr(-1))
        {
            SetLcdState(false);
            return false;
        }
        try
        {
            byte v = (byte)Math.Clamp(pct, 0, 100);
            var db = new DISPLAY_BRIGHTNESS { ucDisplayPolicy = 3, ucACBrightness = v, ucDCBrightness = v };
            if (DeviceIoControl(h, IOCTL_VIDEO_SET_DISPLAY_BRIGHTNESS, ref db,
                    (uint)Marshal.SizeOf<DISPLAY_BRIGHTNESS>(), IntPtr.Zero, 0, out _, IntPtr.Zero))
            {
                SetLcdState(true);
                return true;
            }
            SetLcdState(false);
            return false;
        }
        catch
        {
            SetLcdState(false);
            return false;
        }
        finally
        {
            CloseHandle(h);
        }
    }

    static int GetBrightness()
    {
        if (LcdAllowed() && TryGetLcdBrightness(out int l)) return l;
        if (TryGetDdcBrightness(out int d)) return d;
        if (WmiAllowed() && TryGetWmiBrightness(out int w)) return w;
        return softBrightness;
    }

    static void ApplyBrightness(int pct)
    {
        softBrightness = pct;
        if (LcdAllowed() && TrySetLcdBrightness(pct)) return;
        if (TrySetDdcBrightness(pct)) return;
        if (WmiAllowed() && TrySetWmiBrightness(pct)) return;
        TrySetGammaBrightness(pct);
    }

    static bool TryGetWmiBrightness(out int value)
    {
        value = -1;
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
