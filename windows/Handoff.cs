using System.Diagnostics;
using System.Drawing.Drawing2D;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.RegularExpressions;
using Windows.Media.Ocr;
using Windows.Storage.Streams;
using DrawImaging = System.Drawing.Imaging;
using UIA = Interop.UIAutomationClient;
using WinImaging = Windows.Graphics.Imaging;

namespace PCRemote;

sealed record SnapResult(bool Ok, string Action, string Text, string Path, string Err);
sealed record SendResult(bool Ok, string Msg, string Err);
sealed record HandoffContext(string Kind, string Url, string Title, string Text, string ImageB64, int TsSec, string Source);

/// <summary>
/// Pengelola Snap-to-PC (Auto-Paste Gambar, Windows 11 Native Offline OCR, Simpan &amp; Buka)
/// serta Continuity Handoff dua arah (Share dari HP ke PC &amp; Continue on Phone dengan UIA Browser URL + YouTube Timestamp).
/// 0 driver tambahan, 0 MB RAM saat idle, streaming file chunked &lt; 256 KB RAM.
/// </summary>
static class Handoff
{
    static readonly Guid FolderIdDownloads = new("374DE290-123F-4565-9164-39C4925E467B");

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    static extern int SHGetKnownFolderPath(ref Guid rfid, uint dwFlags, IntPtr hToken, out IntPtr ppszPath);

    [DllImport("user32.dll", CharSet = CharSet.Unicode)]
    static extern int GetClassNameW(IntPtr hWnd, StringBuilder lpClassName, int nMaxCount);

    static readonly HashSet<string> BrowserProcs = new(StringComparer.OrdinalIgnoreCase)
    {
        "chrome", "msedge", "brave", "firefox", "opera", "vivaldi", "arc", "zen", "thorium", "waterfox",
    };

    static readonly HashSet<string> ShellClasses = new(StringComparer.OrdinalIgnoreCase)
    {
        "Shell_TrayWnd", "Shell_SecondaryTrayWnd", "NotifyIconOverflowWindow",
        "TopLevelWindowForOverflowXamlIsland", "Progman", "WorkerW",
        "TaskListThumbnailWnd", "Windows.UI.Core.CoreWindow", "Xaml_WindowedPopupClass",
    };

    static readonly HashSet<string> DangerousExts = new(StringComparer.OrdinalIgnoreCase)
    {
        ".exe", ".msi", ".msp", ".bat", ".cmd", ".ps1", ".vbs", ".vbe", ".js", ".jse",
        ".wsf", ".wsh", ".scr", ".pif", ".com", ".cpl", ".hta", ".reg", ".lnk", ".jar",
    };

    static readonly Regex DomainLikeRx = new(
        @"^(?:[a-zA-Z0-9](?:[a-zA-Z0-9\-]{0,61}[a-zA-Z0-9])?\.)+[a-zA-Z]{2,24}(?::\d{1,5})?(?:/[^\s]*)?$",
        RegexOptions.Compiled);

    static readonly Regex LocalhostLikeRx = new(
        @"^(?:localhost|(?:\d{1,3}\.){3}\d{1,3})(?::\d{1,5})(?:/[^\s]*)?$",
        RegexOptions.Compiled | RegexOptions.IgnoreCase);

    static readonly DrawImaging.ImageCodecInfo? JpegCodec = DrawImaging.ImageCodecInfo.GetImageEncoders()
        .FirstOrDefault(c => c.FormatID == DrawImaging.ImageFormat.Jpeg.Guid);

    public static string GetDownloadsRoot()
    {
        try
        {
            var g = FolderIdDownloads;
            if (SHGetKnownFolderPath(ref g, 0, IntPtr.Zero, out IntPtr pPath) == 0 && pPath != IntPtr.Zero)
            {
                try
                {
                    string? s = Marshal.PtrToStringUni(pPath);
                    if (!string.IsNullOrWhiteSpace(s) && Directory.Exists(s))
                        return Path.Combine(s, "AllDeck");
                }
                finally { Marshal.FreeCoTaskMem(pPath); }
            }
        }
        catch { }
        return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads", "AllDeck");
    }

    public static string SanitizeFileName(string? raw, string fallback = "file.bin")
    {
        string name = Path.GetFileName((raw ?? "").Trim());
        if (string.IsNullOrWhiteSpace(name)) name = fallback;
        var invalid = Path.GetInvalidFileNameChars();
        var sb = new StringBuilder(name.Length);
        foreach (char ch in name)
            sb.Append(Array.IndexOf(invalid, ch) >= 0 || ch < 32 ? '_' : ch);
        string clean = sb.ToString().Trim().Trim('.');
        if (clean.Length == 0) clean = fallback;
        if (clean.Length > 140)
        {
            string ext = Path.GetExtension(clean);
            string stem = Path.GetFileNameWithoutExtension(clean);
            clean = stem[..Math.Max(1, 140 - ext.Length)] + ext;
        }
        return clean;
    }

    public static string UniquePath(string dir, string fileName)
    {
        Directory.CreateDirectory(dir);
        string path = Path.Combine(dir, fileName);
        if (!File.Exists(path)) return path;
        string stem = Path.GetFileNameWithoutExtension(fileName);
        string ext = Path.GetExtension(fileName);
        for (int i = 2; i < 10000; i++)
        {
            string cand = Path.Combine(dir, $"{stem} ({i}){ext}");
            if (!File.Exists(cand)) return cand;
        }
        return Path.Combine(dir, $"{stem}_{DateTime.Now:HHmmssfff}{ext}");
    }

    static bool SetClipboardImageSta(byte[] imgBytes, out string err)
    {
        err = "";
        bool ok = false;
        string localErr = "";
        var th = new Thread(() =>
        {
            try
            {
                using var ms = new MemoryStream(imgBytes, writable: false);
                using var raw = Image.FromStream(ms, useEmbeddedColorManagement: false, validateImageData: true);
                using var bmp = new Bitmap(raw.Width, raw.Height, DrawImaging.PixelFormat.Format32bppArgb);
                using (var g = Graphics.FromImage(bmp))
                {
                    g.CompositingMode = CompositingMode.SourceCopy;
                    g.DrawImage(raw, 0, 0, raw.Width, raw.Height);
                }
                for (int i = 0; i < 4; i++)
                {
                    try
                    {
                        Clipboard.SetImage(bmp);
                        ok = true;
                        return;
                    }
                    catch (Exception ex)
                    {
                        localErr = ex.Message;
                        Thread.Sleep(45);
                    }
                }
            }
            catch (Exception ex)
            {
                localErr = ex.Message;
            }
        });
        th.SetApartmentState(ApartmentState.STA);
        th.IsBackground = true;
        th.Start();
        if (!th.Join(4000)) localErr = "Clipboard timeout";
        err = localErr;
        return ok;
    }

    public static async Task<SnapResult> ProcessSnapAsync(string? action, byte[] imgBytes, bool autoPaste)
    {
        if (imgBytes == null || imgBytes.Length == 0)
            return new SnapResult(false, action ?? "", "", "", "Empty image data");
        if (imgBytes.Length > 12 * 1024 * 1024)
            return new SnapResult(false, action ?? "", "", "", "Image too large (max 12 MB)");

        string act = (action ?? "paste_image").Trim().ToLowerInvariant();
        switch (act)
        {
            case "paste_image":
            {
                if (!SetClipboardImageSta(imgBytes, out var err))
                    return new SnapResult(false, act, "", "", string.IsNullOrWhiteSpace(err) ? "Failed to copy image to clipboard" : err);
                if (autoPaste)
                {
                    await Task.Delay(55);
                    Input.EnqueueCombo(new List<string> { "ctrl" }, "V");
                }
                return new SnapResult(true, act, "", "", "");
            }

            case "ocr":
            {
                var (ok, text, err) = await RunWindowsOcrAsync(imgBytes);
                if (!ok) return new SnapResult(false, act, "", "", err);
                if (string.IsNullOrWhiteSpace(text))
                    return new SnapResult(false, act, "", "", "No text detected in image");

                ClipboardHelper.SetText(text);
                if (autoPaste)
                {
                    await Task.Delay(55);
                    Input.EnqueueCombo(new List<string> { "ctrl" }, "V");
                }
                string preview = text.Length > 12000 ? text[..12000] : text;
                return new SnapResult(true, act, preview, "", "");
            }

            case "save_open":
            case "save":
            {
                try
                {
                    string dir = Path.Combine(GetDownloadsRoot(), "Scans");
                    string file = UniquePath(dir, $"Snap_{DateTime.Now:yyyyMMdd_HHmmss}.jpg");
                    await File.WriteAllBytesAsync(file, imgBytes);
                    if (act == "save_open")
                        Process.Start(new ProcessStartInfo(file) { UseShellExecute = true });
                    return new SnapResult(true, act, "", file, "");
                }
                catch (Exception ex)
                {
                    return new SnapResult(false, act, "", "", "Failed to save image: " + ex.Message);
                }
            }

            default:
                return new SnapResult(false, act, "", "", "Unsupported snap action");
        }
    }

    static async Task<(bool Ok, string Text, string Err)> RunWindowsOcrAsync(byte[] imgBytes)
    {
        try
        {
            OcrEngine? engine = null;
            try { engine = OcrEngine.TryCreateFromUserProfileLanguages(); } catch { }
            if (engine == null)
            {
                var avail = OcrEngine.AvailableRecognizerLanguages;
                var pref = avail.FirstOrDefault(l => l.LanguageTag.StartsWith("en", StringComparison.OrdinalIgnoreCase))
                    ?? avail.FirstOrDefault();
                if (pref != null) engine = OcrEngine.TryCreateFromLanguage(pref);
            }
            if (engine == null)
                return (false, "", "Windows OCR language pack is not installed on this PC.");

            using var stream = new InMemoryRandomAccessStream();
            using (var writer = new DataWriter(stream.GetOutputStreamAt(0)))
            {
                writer.WriteBytes(imgBytes);
                await writer.StoreAsync();
                writer.DetachStream();
            }
            stream.Seek(0);

            var decoder = await WinImaging.BitmapDecoder.CreateAsync(stream);
            uint pw = decoder.PixelWidth;
            uint ph = decoder.PixelHeight;
            uint maxDim = OcrEngine.MaxImageDimension;

            var transform = new WinImaging.BitmapTransform();
            if (pw > maxDim || ph > maxDim)
            {
                double scale = Math.Min((double)maxDim / pw, (double)maxDim / ph);
                transform.ScaledWidth = Math.Max(1u, (uint)Math.Round(pw * scale));
                transform.ScaledHeight = Math.Max(1u, (uint)Math.Round(ph * scale));
                transform.InterpolationMode = WinImaging.BitmapInterpolationMode.Fant;
            }
            var sb = await decoder.GetSoftwareBitmapAsync(
                WinImaging.BitmapPixelFormat.Bgra8,
                WinImaging.BitmapAlphaMode.Premultiplied,
                transform,
                WinImaging.ExifOrientationMode.RespectExifOrientation,
                WinImaging.ColorManagementMode.DoNotColorManage);

            using (sb)
            {
                var res = await engine.RecognizeAsync(sb);
                if (res == null || res.Lines.Count == 0)
                    return (true, "", "");

                var text = string.Join("\r\n", res.Lines
                    .Select(l => (l.Text ?? "").Trim())
                    .Where(t => t.Length > 0));
                return (true, text, "");
            }
        }
        catch (Exception ex)
        {
            return (false, "", "OCR failed: " + ex.Message);
        }
    }

    public static async Task<SendResult> HandleSendAsync(string? kind, string? value, string? action)
    {
        string v = (value ?? "").Trim();
        if (v.Length == 0) return new SendResult(false, "", "Content is empty");

        string k = (kind ?? "text").Trim().ToLowerInvariant();
        string act = (action ?? (k == "url" ? "open" : "paste")).Trim().ToLowerInvariant();

        if (k == "url" && act == "open")
        {
            if (!TryNormalizeHttpUrl(v, out string cleanUrl))
                return new SendResult(false, "", "Invalid HTTP/HTTPS link");
            try
            {
                Process.Start(new ProcessStartInfo(cleanUrl) { UseShellExecute = true });
                return new SendResult(true, "Opened in PC browser", "");
            }
            catch (Exception ex)
            {
                return new SendResult(false, "", "Failed to open link: " + ex.Message);
            }
        }

        if (act == "paste")
        {
            if (!ClipboardHelper.SetText(v))
                return new SendResult(false, "", "Failed to access PC clipboard");
            await Task.Delay(50);
            Input.EnqueueCombo(new List<string> { "ctrl" }, "V");
            return new SendResult(true, "Pasted on PC", "");
        }

        if (!ClipboardHelper.SetText(v))
            return new SendResult(false, "", "Failed to copy to PC clipboard");
        return new SendResult(true, "Copied to PC clipboard", "");
    }

    public static bool TryNormalizeHttpUrl(string? raw, out string url)
    {
        url = "";
        if (string.IsNullOrWhiteSpace(raw)) return false;
        string s = raw.Trim();
        if (s.Contains('\r') || s.Contains('\n') || s.Contains(' ')) return false;
        if (s.StartsWith("http://", StringComparison.OrdinalIgnoreCase) ||
            s.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            if (Uri.TryCreate(s, UriKind.Absolute, out var u) &&
                (u.Scheme == Uri.UriSchemeHttp || u.Scheme == Uri.UriSchemeHttps) &&
                !string.IsNullOrWhiteSpace(u.Host))
            {
                url = u.AbsoluteUri;
                return true;
            }
            return false;
        }
        // Browser Chromium sering menyembunyikan "https://" di Address Bar (mis. youtube.com/watch?v=...)
        if (DomainLikeRx.IsMatch(s) || LocalhostLikeRx.IsMatch(s))
        {
            string scheme = LocalhostLikeRx.IsMatch(s) ? "http://" : "https://";
            if (Uri.TryCreate(scheme + s, UriKind.Absolute, out var u) && !string.IsNullOrWhiteSpace(u.Host))
            {
                url = u.AbsoluteUri;
                return true;
            }
        }
        return false;
    }

    // ---- Continue on Phone (Windows -> Android) ----
    public static Task<HandoffContext> CapturePcContextAsync(MediaSnap? curMedia) =>
        Task.Run(() => CapturePcContextCore(curMedia));

    static HandoffContext CapturePcContextCore(MediaSnap? curMedia)
    {
        // 1. Cari jendela paling atas yang bukan AllDeck & bukan Shell/Taskbar (aman dipanggil dari HP maupun klik Tray!)
        var (hwnd, proc, winTitle) = FindTopUserWindow();
        if (hwnd != IntPtr.Zero && BrowserProcs.Contains(proc))
        {
            string? rawUrl = ReadBrowserUrlWithTimeout(hwnd, 450);
            if (TryNormalizeHttpUrl(rawUrl, out string url))
            {
                int tsSec = 0;
                url = MaybeAttachYouTubeTimestamp(url, winTitle, proc, curMedia, out tsSec);
                string cleanTitle = string.IsNullOrWhiteSpace(winTitle) ? url : winTitle;
                return new HandoffContext("url", url, cleanTitle, "", "", tsSec, FriendlyBrowserName(proc));
            }
        }

        // 2. Cadangan: baca Clipboard Windows (URL -> Teks -> Gambar)
        return ReadClipboardContextSta();
    }

    static (IntPtr Hwnd, string Proc, string Title) FindTopUserWindow()
    {
        int myPid = Environment.ProcessId;
        IntPtr shell = Native.GetShellWindow();
        IntPtr bestHwnd = IntPtr.Zero;
        string bestProc = "";
        string bestTitle = "";

        // Cek jendela foreground terlebih dahulu bila bukan AllDeck / Shell
        IntPtr fg = Native.GetForegroundWindow();
        if (TryInspectCandidateWindow(fg, myPid, shell, out var fp, out var ft))
            return (fg, fp, ft);

        // Bila foreground adalah AllDeck atau Taskbar (mis. klik Tray "Send to Phone"), pindai Z-order teratas!
        Native.EnumWindows((h, _) =>
        {
            if (TryInspectCandidateWindow(h, myPid, shell, out var p, out var t))
            {
                bestHwnd = h;
                bestProc = p;
                bestTitle = t;
                return false;
            }
            return true;
        }, IntPtr.Zero);

        return (bestHwnd, bestProc, bestTitle);
    }

    static bool TryInspectCandidateWindow(IntPtr h, int myPid, IntPtr shell, out string proc, out string title)
    {
        proc = ""; title = "";
        if (h == IntPtr.Zero || h == shell) return false;
        if (!Native.IsWindowVisible(h) || Native.IsIconic(h)) return false;

        int ex = Native.GetWindowLongW(h, Native.GWL_EXSTYLE);
        if ((ex & Native.WS_EX_TOOLWINDOW) != 0) return false;

        if (Native.DwmGetWindowAttribute(h, Native.DWMWA_CLOAKED, out int cloaked, sizeof(int)) == 0 && cloaked != 0)
            return false;

        var clsSb = new StringBuilder(128);
        if (GetClassNameW(h, clsSb, clsSb.Capacity) > 0 && ShellClasses.Contains(clsSb.ToString()))
            return false;

        int tlen = Native.GetWindowTextLengthW(h);
        if (tlen <= 0) return false;
        var tsb = new StringBuilder(Math.Min(tlen + 1, 512));
        Native.GetWindowTextW(h, tsb, tsb.Capacity);
        title = tsb.ToString().Trim();
        if (title.Length == 0) return false;

        Native.GetWindowThreadProcessId(h, out uint pid);
        if (pid == 0 || pid == (uint)myPid) return false;

        try
        {
            using var pr = Process.GetProcessById((int)pid);
            proc = pr.ProcessName ?? "";
        }
        catch { return false; }

        if (string.Equals(proc, "explorer", StringComparison.OrdinalIgnoreCase) &&
            (title.Equals("Program Manager", StringComparison.OrdinalIgnoreCase)))
            return false;

        return proc.Length > 0;
    }

    static string FriendlyBrowserName(string proc) => proc.ToLowerInvariant() switch
    {
        "chrome" => "Chrome",
        "msedge" => "Edge",
        "brave" => "Brave",
        "firefox" => "Firefox",
        "opera" => "Opera",
        "vivaldi" => "Vivaldi",
        "arc" => "Arc",
        "zen" => "Zen",
        "thorium" => "Thorium",
        "waterfox" => "Waterfox",
        _ => proc,
    };

    /// <summary>
    /// Membaca URL Address Bar browser lewat UI Automation BFS dangkal yang MELEWATI node Document (50030)
    /// sehingga ~10 ms, bebas menyentuh DOM web, bebas bahasa OS, dan seluruh objek COM dibersihkan rapi.
    /// </summary>
    static string? ReadBrowserUrlWithTimeout(IntPtr hwnd, int timeoutMs)
    {
        string? result = null;
        var done = new ManualResetEventSlim(false);
        var th = new Thread(() =>
        {
            try { result = ReadBrowserUrlUia(hwnd); }
            catch { }
            finally { done.Set(); }
        });
        th.SetApartmentState(ApartmentState.MTA);
        th.IsBackground = true;
        th.Start();
        done.Wait(timeoutMs);
        return result;
    }

    static string? ReadBrowserUrlUia(IntPtr hwnd)
    {
        const int UIA_EditControlTypeId = 50004;
        const int UIA_DocumentControlTypeId = 50030;
        const int UIA_ValuePatternId = 10002;

        UIA.IUIAutomation? uia = null;
        UIA.IUIAutomationTreeWalker? walker = null;
        UIA.IUIAutomationElement? root = null;
        var queue = new Queue<(UIA.IUIAutomationElement El, int Depth)>();
        try
        {
            try { uia = new UIA.CUIAutomation8(); }
            catch { uia = new UIA.CUIAutomation(); }
            if (uia is UIA.IUIAutomation2 uia2)
            {
                try
                {
                    uia2.TransactionTimeout = 400;
                    uia2.ConnectionTimeout = 400;
                }
                catch { }
            }
            walker = uia.ControlViewWalker;
            root = uia.ElementFromHandle(hwnd);
            if (root == null) return null;

            queue.Enqueue((root, 0));
            root = null; // kepemilikan dipindah ke queue

            int visited = 0;
            string? fallbackUrl = null;
            while (queue.Count > 0 && visited < 150)
            {
                var (cur, depth) = queue.Dequeue();
                visited++;
                try
                {
                    int ct = 0;
                    try { ct = cur.CurrentControlType; } catch { }

                    // Jangan pernah turun ke DOM halaman web (Document) -> 10× lebih cepat & tidak salah baca input form web!
                    if (ct == UIA_DocumentControlTypeId) continue;

                    if (ct == UIA_EditControlTypeId)
                    {
                        object? patObj = null;
                        try
                        {
                            patObj = cur.GetCurrentPattern(UIA_ValuePatternId);
                            if (patObj is UIA.IUIAutomationValuePattern vp)
                            {
                                string? val = vp.CurrentValue;
                                if (TryNormalizeHttpUrl(val, out var cleanUrl))
                                {
                                    string name = "";
                                    string accKey = "";
                                    try { name = cur.CurrentName ?? ""; } catch { }
                                    try { accKey = cur.CurrentAccessKey ?? ""; } catch { }
                                    bool highConf = accKey.Contains("Ctrl+L", StringComparison.OrdinalIgnoreCase)
                                        || name.Contains("address", StringComparison.OrdinalIgnoreCase)
                                        || name.Contains("url", StringComparison.OrdinalIgnoreCase)
                                        || name.Contains("alamat", StringComparison.OrdinalIgnoreCase)
                                        || name.Contains("bilah", StringComparison.OrdinalIgnoreCase)
                                        || name.Contains("search", StringComparison.OrdinalIgnoreCase);
                                    if (highConf) return cleanUrl;
                                    fallbackUrl ??= cleanUrl;
                                }
                            }
                        }
                        catch { }
                        finally { ReleaseCom(patObj); }
                        continue;
                    }

                    if (depth >= 9) continue;

                    UIA.IUIAutomationElement? child = null;
                    try { child = walker.GetFirstChildElement(cur); } catch { }
                    int sibs = 0;
                    while (child != null && sibs < 40)
                    {
                        sibs++;
                        UIA.IUIAutomationElement? next = null;
                        try { next = walker.GetNextSiblingElement(child); } catch { }
                        queue.Enqueue((child, depth + 1));
                        child = next;
                    }
                    ReleaseCom(child);
                }
                finally
                {
                    ReleaseCom(cur);
                }
            }
            return fallbackUrl;
        }
        finally
        {
            while (queue.Count > 0) ReleaseCom(queue.Dequeue().El);
            ReleaseCom(root);
            ReleaseCom(walker);
            ReleaseCom(uia);
        }
    }

    static void ReleaseCom(object? o)
    {
        if (o != null && Marshal.IsComObject(o))
        {
            try { Marshal.ReleaseComObject(o); } catch { }
        }
    }

    static string MaybeAttachYouTubeTimestamp(string url, string winTitle, string proc, MediaSnap? media, out int tsSec)
    {
        tsSec = 0;
        if (media == null || !media.Active || media.Pos < 2.0) return url;
        if (media.Dur > 5.0 && media.Pos >= media.Dur - 3.0) return url;
        if (!Uri.TryCreate(url, UriKind.Absolute, out var u)) return url;

        string host = u.Host.ToLowerInvariant();
        bool isYtWatch = (host.EndsWith("youtube.com", StringComparison.Ordinal) &&
                          u.AbsolutePath.Equals("/watch", StringComparison.OrdinalIgnoreCase))
                         || (host == "youtu.be" && u.AbsolutePath.Length > 2);
        if (!isYtWatch) return url;

        // Pastikan sesi media yang sedang aktif memang cocok dengan tab YouTube (bukan Spotify di latar!)
        bool matchBrowser = !string.IsNullOrWhiteSpace(media.App) &&
                            (media.App.Contains(FriendlyBrowserName(proc), StringComparison.OrdinalIgnoreCase)
                             || media.App.Contains(proc, StringComparison.OrdinalIgnoreCase));
        bool matchTitle = !string.IsNullOrWhiteSpace(media.Title) &&
                          winTitle.Contains(media.Title, StringComparison.OrdinalIgnoreCase);
        if (!matchBrowser && !matchTitle) return url;

        tsSec = (int)Math.Floor(media.Pos);
        if (tsSec < 2) { tsSec = 0; return url; }

        // Ganti atau tambahkan parameter t=<detik>s secara bersih
        string q = u.Query.TrimStart('?');
        var parts = q.Length == 0
            ? new List<string>()
            : q.Split('&', StringSplitOptions.RemoveEmptyEntries)
               .Where(p => !p.StartsWith("t=", StringComparison.OrdinalIgnoreCase))
               .ToList();
        parts.Add($"t={tsSec}s");
        var ub = new UriBuilder(u) { Query = string.Join("&", parts) };
        return ub.Uri.AbsoluteUri;
    }

    static HandoffContext ReadClipboardContextSta()
    {
        HandoffContext result = new("empty", "", "", "", "", 0, "");
        var th = new Thread(() =>
        {
            for (int attempt = 0; attempt < 3; attempt++)
            {
                try
                {
                    if (Clipboard.ContainsText())
                    {
                        string t = Clipboard.GetText()?.Trim() ?? "";
                        if (t.Length > 0)
                        {
                            if (TryNormalizeHttpUrl(t, out string url) && t.StartsWith("http", StringComparison.OrdinalIgnoreCase))
                                result = new HandoffContext("url", url, "Clipboard Link", "", "", 0, "Clipboard");
                            else
                                result = new HandoffContext("text", "", "PC Clipboard", t.Length > 32000 ? t[..32000] : t, "", 0, "Clipboard");
                            return;
                        }
                    }
                    if (Clipboard.ContainsImage())
                    {
                        using var img = Clipboard.GetImage();
                        if (img != null)
                        {
                            string b64 = EncodeImageToJpegBase64(img, 1920, 86L);
                            if (b64.Length > 0 && b64.Length <= 3_500_000)
                            {
                                result = new HandoffContext("image", "", "PC Clipboard Image", "", b64, 0, "Clipboard");
                                return;
                            }
                        }
                    }
                    return;
                }
                catch { Thread.Sleep(40); }
            }
        });
        th.SetApartmentState(ApartmentState.STA);
        th.IsBackground = true;
        th.Start();
        th.Join(1800);
        return result;
    }

    static string EncodeImageToJpegBase64(Image img, int maxSide, long quality)
    {
        int w = img.Width, h = img.Height;
        if (w <= 0 || h <= 0) return "";
        double scale = Math.Min(1.0, (double)maxSide / Math.Max(w, h));
        int tw = Math.Max(1, (int)Math.Round(w * scale));
        int th = Math.Max(1, (int)Math.Round(h * scale));
        using var bmp = new Bitmap(tw, th, DrawImaging.PixelFormat.Format24bppRgb);
        using (var g = Graphics.FromImage(bmp))
        {
            g.InterpolationMode = InterpolationMode.HighQualityBicubic;
            g.DrawImage(img, 0, 0, tw, th);
        }
        using var ms = new MemoryStream();
        if (JpegCodec != null)
        {
            using var ep = new DrawImaging.EncoderParameters(1);
            ep.Param[0] = new DrawImaging.EncoderParameter(DrawImaging.Encoder.Quality, quality);
            bmp.Save(ms, JpegCodec, ep);
        }
        else
        {
            bmp.Save(ms, DrawImaging.ImageFormat.Jpeg);
        }
        return Convert.ToBase64String(ms.GetBuffer(), 0, (int)ms.Length);
    }

    // ---- Streaming Chunked File Receiver (Android Share -> PC Downloads\AllDeck, maks 100 MB, < 256 KB RAM) ----
    public sealed class FileReceiver : IDisposable
    {
        const long MaxBytes = 100L * 1024 * 1024;
        readonly object gate = new();
        readonly Dictionary<string, UploadEntry> uploads = new(StringComparer.Ordinal);

        sealed class UploadEntry
        {
            public int ClientId;
            public string Id = "";
            public string FileName = "";
            public string Action = "save_open";
            public string PartPath = "";
            public FileStream Stream = null!;
            public long ExpectedSize;
            public long Written;
            public int ExpectedSeq;
        }

        public (bool Ok, string Err) Start(int clientId, string id, string? rawName, long expectedSize, string? action)
        {
            if (string.IsNullOrWhiteSpace(id)) return (false, "Invalid transfer ID");
            if (expectedSize < 0 || expectedSize > MaxBytes) return (false, "File too large (max 100 MB)");
            string cleanName = SanitizeFileName(rawName, $"Shared_{DateTime.Now:yyyyMMdd_HHmmss}.bin");
            string dir = GetDownloadsRoot();
            string act = (action ?? "save_open").Trim().ToLowerInvariant();
            string partPath = Path.Combine(dir, $".{Guid.NewGuid():N}.part");
            try
            {
                Directory.CreateDirectory(dir);
                var fs = new FileStream(partPath, FileMode.CreateNew, FileAccess.Write, FileShare.None, 65536, FileOptions.SequentialScan);
                lock (gate)
                {
                    // Bersihkan transfer menggantung milik klien yang sama
                    foreach (var old in uploads.Values.Where(u => u.ClientId == clientId).ToList())
                        AbortLocked(old.Id);

                    uploads[id] = new UploadEntry
                    {
                        ClientId = clientId,
                        Id = id,
                        FileName = cleanName,
                        Action = act,
                        PartPath = partPath,
                        Stream = fs,
                        ExpectedSize = expectedSize,
                        Written = 0,
                        ExpectedSeq = 0,
                    };
                }
                return (true, "");
            }
            catch (Exception ex)
            {
                try { if (File.Exists(partPath)) File.Delete(partPath); } catch { }
                return (false, "Failed to start transfer: " + ex.Message);
            }
        }

        public (bool Ok, bool ShouldAck, int Seq, string Err) WriteChunk(int clientId, string id, int seq, string? b64)
        {
            if (string.IsNullOrEmpty(b64)) return (true, false, seq, "");
            byte[] bytes;
            try { bytes = Convert.FromBase64String(b64); }
            catch { return (false, false, seq, "Corrupt chunk data"); }

            lock (gate)
            {
                if (!uploads.TryGetValue(id, out var u) || u.ClientId != clientId)
                    return (false, false, seq, "Transfer session not found");
                if (seq != u.ExpectedSeq)
                {
                    AbortLocked(id);
                    return (false, false, seq, "Out-of-order chunk");
                }
                if (u.Written + bytes.Length > MaxBytes)
                {
                    AbortLocked(id);
                    return (false, false, seq, "File exceeds 100 MB limit");
                }
                try
                {
                    u.Stream.Write(bytes, 0, bytes.Length);
                    u.Written += bytes.Length;
                    u.ExpectedSeq++;
                    bool ack = (u.ExpectedSeq % 8) == 0;
                    return (true, ack, seq, "");
                }
                catch (Exception ex)
                {
                    AbortLocked(id);
                    return (false, false, seq, "Write failed: " + ex.Message);
                }
            }
        }

        public async Task<(bool Ok, string Path, string Text, string Msg, string Err)> FinishAsync(int clientId, string id, bool autoPaste)
        {
            UploadEntry? u;
            lock (gate)
            {
                if (!uploads.TryGetValue(id, out u) || u.ClientId != clientId)
                    return (false, "", "", "", "Transfer session not found");
                uploads.Remove(id);
            }

            try
            {
                u.Stream.Flush();
                u.Stream.Dispose();

                // Jika aksi gambar langsung (paste_image / ocr) dari Android Share Gallery -> proses di memori & hapus file .part!
                if (u.Action is "paste_image" or "ocr")
                {
                    byte[] imgBytes = await File.ReadAllBytesAsync(u.PartPath);
                    try { File.Delete(u.PartPath); } catch { }
                    var sr = await ProcessSnapAsync(u.Action, imgBytes, autoPaste);
                    if (!sr.Ok) return (false, "", "", "", sr.Err);
                    string msg = u.Action == "ocr"
                        ? (autoPaste ? "OCR text pasted on PC" : "OCR text copied to PC")
                        : (autoPaste ? "Image pasted on PC" : "Image copied to PC");
                    return (true, "", sr.Text, msg, "");
                }

                string dir = GetDownloadsRoot();
                string finalPath = UniquePath(dir, u.FileName);
                File.Move(u.PartPath, finalPath);

                if (u.Action == "save_open")
                {
                    string ext = Path.GetExtension(finalPath);
                    if (DangerousExts.Contains(ext))
                    {
                        // Aman: jangan eksekusi otomatis file biner/skrip, cukup sorot di File Explorer!
                        Process.Start(new ProcessStartInfo("explorer.exe", $"/select,\"{finalPath}\"") { UseShellExecute = false });
                        return (true, finalPath, "", $"Saved safely: {Path.GetFileName(finalPath)}", "");
                    }
                    Process.Start(new ProcessStartInfo(finalPath) { UseShellExecute = true });
                    return (true, finalPath, "", $"Opened: {Path.GetFileName(finalPath)}", "");
                }

                return (true, finalPath, "", $"Saved to Downloads\\AllDeck\\{Path.GetFileName(finalPath)}", "");
            }
            catch (Exception ex)
            {
                try { u.Stream.Dispose(); } catch { }
                try { if (File.Exists(u.PartPath)) File.Delete(u.PartPath); } catch { }
                return (false, "", "", "", "Failed to finalize file: " + ex.Message);
            }
        }

        public void Abort(int clientId, string id)
        {
            lock (gate)
            {
                if (uploads.TryGetValue(id, out var u) && u.ClientId == clientId)
                    AbortLocked(id);
            }
        }

        public void AbortAllForClient(int clientId)
        {
            lock (gate)
            {
                foreach (var id in uploads.Values.Where(u => u.ClientId == clientId).Select(u => u.Id).ToList())
                    AbortLocked(id);
            }
        }

        void AbortLocked(string id)
        {
            if (!uploads.Remove(id, out var u)) return;
            try { u.Stream.Dispose(); } catch { }
            try { if (File.Exists(u.PartPath)) File.Delete(u.PartPath); } catch { }
        }

        public void Dispose()
        {
            lock (gate)
            {
                foreach (var id in uploads.Keys.ToList()) AbortLocked(id);
            }
        }
    }
}
