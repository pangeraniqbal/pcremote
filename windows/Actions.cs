using System.Diagnostics;
using System.Text.Json;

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

    static void Run(string args) =>
        Process.Start(new ProcessStartInfo("shutdown.exe", args) { UseShellExecute = false, CreateNoWindow = true });
}

record AppEntry(string Id, string Name);

static class Launcher
{
    static List<AppEntry>? cache;
    static DateTime cachedAt;
    static readonly object Gate = new();

    /// <summary>Daftar semua aplikasi (desktop + Store) seperti di menu Start, via shell:AppsFolder.</summary>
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
                    for (int i = 0; i < n; i++)
                    {
                        try
                        {
                            dynamic it = items.Item(i);
                            string name = it.Name;
                            string path = it.Path;
                            if (!string.IsNullOrWhiteSpace(name) && !string.IsNullOrWhiteSpace(path))
                                list.Add(new AppEntry(path, name));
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
            cache = list.GroupBy(a => a.Id).Select(g => g.First())
                        .OrderBy(a => a.Name, StringComparer.OrdinalIgnoreCase).ToList();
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
}

/// <summary>Menjalankan macro (rangkaian langkah + jeda) di sisi PC supaya tetap jalan walau HP terputus.</summary>
sealed class MacroRunner
{
    CancellationTokenSource? cts;

    public void Cancel() => cts?.Cancel();

    public void Run(JsonElement steps, Action<string> onError)
    {
        if (steps.ValueKind != JsonValueKind.Array) return;
        var list = new List<JsonElement>();
        foreach (var e in steps.EnumerateArray())
        {
            if (list.Count >= 50) break;
            list.Add(e.Clone());   // wajib Clone: JsonDocument asal akan di-dispose
        }

        var local = new CancellationTokenSource();
        Interlocked.Exchange(ref cts, local)?.Cancel();
        var ct = local.Token;

        _ = Task.Run(async () =>
        {
            try
            {
                foreach (var s in list)
                {
                    ct.ThrowIfCancellationRequested();
                    var k = J.Str(s, "k");
                    switch (k)
                    {
                        case "launch": Launcher.Launch(J.Str(s, "v") ?? ""); break;
                        case "url": Launcher.Url(J.Str(s, "v") ?? ""); break;
                        case "key": Input.Combo(J.StrList(s, "mods"), J.Str(s, "key")); break;
                        case "text": Input.Type(0, J.Str(s, "v")); break;
                        case "delay": await Task.Delay(Math.Clamp(J.Int(s, "ms"), 0, 60000), ct); break;
                    }
                    if (k != "delay") await Task.Delay(150, ct);
                }
            }
            catch (OperationCanceledException) { }
            catch (Exception ex) { onError("Macro gagal: " + ex.Message); }
        });
    }
}
